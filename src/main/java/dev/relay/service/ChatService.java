package dev.relay.service;

import dev.relay.config.Settings;
import dev.relay.model.ClientGone;
import dev.relay.model.Entry;
import dev.relay.model.Failure;
import dev.relay.model.Match;
import dev.relay.model.Message;
import dev.relay.model.Model;
import dev.relay.model.Prompt;
import dev.relay.model.Query;
import dev.relay.model.Team;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

@Service
public class ChatService {
  private final Metrics metrics;
  private final Settings cfg;
  private final PromptService prompts;
  private final Providers providers;
  private final SemanticCache cache;
  private final Limits limits;
  private final RequestLog ingestion;

  ChatService(
      Settings cfg,
      PromptService prompts,
      Providers providers,
      SemanticCache cache,
      Limits limits,
      RequestLog ingestion,
      Metrics metrics) {
    this.metrics = metrics;
    this.cfg = cfg;
    this.prompts = prompts;
    this.providers = providers;
    this.cache = cache;
    this.limits = limits;
    this.ingestion = ingestion;
  }

  public Object models() {
    return Map.of(
        "object",
        "list",
        "data",
        cfg.models.stream()
            .filter(cfg::enabled)
            .map(
                m ->
                    Map.of("id", m.id(), "object", "model", "owned_by", m.provider(), "created", 0))
            .toList());
  }

  public void complete(
      Team team, JsonNode body, boolean cacheRequested, boolean fallback, ChatOutput output) {
    if (team == null) team = cfg.team(body.path("team").asString(""));
    Model model = cfg.model(body.path("model").asString(""));
    if (!cfg.enabled(model)) throw new Failure(400, "Provider is not configured");
    String id = "chatcmpl-" + UUID.randomUUID();
    Privacy privacy = new Privacy();
    Query query = parse(body, privacy, id);
    Call call =
        new Call(
            team,
            model,
            query,
            privacy,
            output,
            id,
            body.path("stream").asBoolean(false),
            body.path("stream_options").path("include_usage").asBoolean(false));
    if (call.stream) metrics.begin();
    try {
      boolean useCache = cacheRequested && privacy.count() == 0;
      call.run(useCache, fallback, body.path("user").asString(""));
      // Complete the HTTP body after settlement and cache writes. Kafka metadata
      // waits and the direct database fallback must not delay the client's EOF.
      output.close();
    } catch (ClientGone e) {
      call.status = 499;
      call.reason = "Client disconnected";
    } catch (RuntimeException e) {
      var failure = e instanceof Failure f ? f : new Failure(503, "Gateway dependency unavailable");
      call.status = failure.status;
      call.reason = failure.getMessage();
      output.error(call.status, call.reason);
    } finally {
      Entry entry = call.entry();
      metrics.complete(entry, call.stream, call.model != call.requested);
      ingestion.record(entry);
    }
  }

  private Query parse(JsonNode body, Privacy privacy, String id) {
    Set<String> allowed =
        Set.of(
            "team",
            "model",
            "messages",
            "temperature",
            "max_tokens",
            "max_completion_tokens",
            "stream",
            "stream_options",
            "user",
            "relay_prompt",
            "relay_version",
            "n");
    if (!allowed.containsAll(body.propertyNames()) || body.path("n").asInt(1) != 1)
      throw new Failure(400, "Unsupported option. Relay accepts one text completion");
    JsonNode messages = body.path("messages");
    int max = body.path("max_completion_tokens").asInt(body.path("max_tokens").asInt(512));
    double temp = body.path("temperature").asDouble(0);
    if (!messages.isArray()
        || messages.isEmpty()
        || messages.size() > 128
        || max < 1
        || max > 16384
        || !(temp >= 0 && temp <= 1))
      throw new Failure(400, "Expected 1–128 messages, max_tokens 1–16384 and temperature 0–1");
    List<Message> list = new ArrayList<>();
    String prompt = body.path("relay_prompt").asString("");
    int version = 0;
    if (!prompt.isEmpty()) {
      Prompt p =
          prompts.resolve(
              prompt, body.path("relay_version").asInt(0), body.path("user").asString(id));
      version = p.version();
      list.add(new Message("system", privacy.hide(p.body())));
    }
    for (JsonNode m : messages) {
      String role = m.path("role").asString("");
      if (!Set.of("system", "assistant", "user").contains(role) || !m.path("content").isString())
        throw new Failure(400, "Only text system, user and assistant messages are supported");
      list.add(new Message(role, privacy.hide(m.path("content").asString())));
    }
    if (!list.getLast().role().equals("user")
        || list.getLast().content().isBlank()
        || privacy.count() > 200)
      throw new Failure(400, "End with a nonempty user message and limit sensitive fields to 200");
    return new Query(list, max, temp, prompt, version);
  }

  private class Call {
    final Team team;
    final Model requested;
    Model model;
    final Query query;
    final Privacy privacy;

    final ChatOutput outputSink;
    final String id;
    final boolean stream, includeUsage;
    final long start = System.nanoTime(), created = System.currentTimeMillis() / 1000;
    final StringBuilder answer = new StringBuilder();
    final int inputBound;
    int status = 200, input, output;
    long cost, saved;
    boolean estimated = true, uncertain = false;
    double score = -1;
    String outcome = "bypass", reason = "";
    Providers.Usage usage = new Providers.Usage();

    Call(
        Team team,
        Model model,
        Query query,
        Privacy privacy,
        ChatOutput outputSink,
        String id,
        boolean stream,
        boolean includeUsage) {
      this.team = team;
      this.model = model;
      requested = model;
      this.query = query;
      this.privacy = privacy;
      this.outputSink = outputSink;
      this.id = id;
      this.stream = stream;
      this.includeUsage = includeUsage;

      outputSink.begin(id, created, query.version(), stream);
      inputBound =
          query.messages().stream()
                  .mapToInt(m -> m.content().getBytes(StandardCharsets.UTF_8).length + 32)
                  .sum()
              + 256;
      input = query.messages().stream().mapToInt(m -> (m.content().length() + 3) / 4 + 4).sum();
    }

    Limits.Hold admit(boolean combined, long amount) {
      long began = System.nanoTime();
      try {
        return combined ? limits.admit(team, amount) : limits.reserve(team, amount);
      } finally {
        metrics.admission(System.nanoTime() - began);
      }
    }

    void settle(Limits.Hold hold, long charge) {
      long began = System.nanoTime();
      try {
        limits.settle(hold, charge);
      } finally {
        metrics.settlement(System.nanoTime() - began);
      }
    }

    void run(boolean useCache, boolean fallback, String user) {
      if (useCache) limits.check(team);
      var lookup = useCache ? cache.find(team, model, query, user) : null;
      if (lookup != null) {
        if (lookup.match() != null) score = lookup.match().score();
        outcome = lookup.hit() ? "hit" : "miss";
      }
      outputSink.cache(outcome);
      if (lookup != null && lookup.hit()) {
        Match hit = lookup.match();
        input = hit.input();
        output = hit.output();
        saved = model.cost(input, output);
        outputSink.model(model.id());
        answer.append(hit.answer());
        if (stream) delta(hit.answer());
        finish();
        return;
      }
      List<Model> plan = providers.plan(model, fallback);
      for (Model next : plan) {
        model = next;
        outputSink.model(model.id());
        usage = new Providers.Usage();
        long amount = model.cost(inputBound, query.max());
        var hold = admit(!useCache && next == requested, amount);
        try {
          providers.stream(model, query, usage, this::receive);
        } catch (ClientGone e) {
          cost += hold.amount();
          throw e;
        } catch (Failure f) {
          // A dropped connection may still have generated billable tokens.
          if (answer.isEmpty()
              && (f.status < 500
                  || f.getMessage().startsWith("Provider returned")
                  || f.getMessage().equals("Circuit open"))) settle(hold, 0);
          else {
            cost += hold.amount();
            uncertain = true;
          }
          if (!answer.isEmpty() || next == plan.getLast() || (f.status != 429 && f.status < 500))
            throw f;
          reason = "Fallback after " + model.provider() + " " + f.status;
          continue;
        }
        boolean missingUsage = usage.input < 0 || usage.output < 0;
        estimated = uncertain || missingUsage;
        if (usage.input >= 0) input = usage.input;
        if (usage.output >= 0) output = usage.output;
        long charge = model.cost(input, output);
        if (missingUsage && !cfg.demo) charge = hold.amount();
        cost += charge;
        settle(hold, charge);
        finish();
        if (model == requested && usage.finish.equals("stop") && (!missingUsage || cfg.demo))
          cache.save(lookup, answer.toString(), input, output);
        return;
      }
    }

    void receive(String text) {
      answer.append(text);
      if (answer.length() > 512000) throw new Failure(502, "Provider output too long");
      output = (answer.length() + 3) / 4;
      if (stream) delta(privacy.restore(text, false));
    }

    private boolean firstFrame = true;

    void delta(String text) {
      if (text.isEmpty()) return;
      if (firstFrame) {
        firstFrame = false;
        metrics.first(System.nanoTime() - start);
      }
      double estimatedCost = outcome.equals("hit") ? 0 : (cost + model.cost(input, output)) / 1e9;
      outputSink.delta(text, input + output, estimatedCost);
    }

    void finish() {
      if (stream) delta(privacy.restore("", true));
      String text = stream ? "" : privacy.restore(answer.toString(), true);
      outputSink.finish(
          new ChatOutput.Result(text, usage.finish, input, output, cost, estimated, outcome),
          includeUsage);
    }

    Entry entry() {
      return new Entry(
          id,
          System.currentTimeMillis(),
          team.name(),
          model.id(),
          requested.id(),
          status,
          (System.nanoTime() - start) / 1000000,
          input,
          output,
          cost,
          saved,
          outcome,
          score,
          privacy.count(),
          query,
          Privacy.scrub(answer.toString()),
          reason,
          estimated);
    }
  }
}
