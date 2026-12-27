package dev.relay;

import static dev.relay.Settings.JSON;

import jakarta.servlet.http.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

@RestController
class Gateway {
  private final Metrics metrics;
  private final Settings cfg;
  private final Store store;
  private final Providers providers;
  private final SemanticCache cache;
  private final Limits limits;
  private final RequestLog ingestion;

  Gateway(
      Settings cfg,
      Store store,
      Providers providers,
      SemanticCache cache,
      Limits limits,
      RequestLog ingestion,
      Metrics metrics) {
    this.metrics = metrics;
    this.cfg = cfg;
    this.store = store;
    this.providers = providers;
    this.cache = cache;
    this.limits = limits;
    this.ingestion = ingestion;
  }

  @GetMapping("/v1/models")
  Object models() {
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

  @PostMapping("/v1/ratings")
  void vote(@RequestBody Rating r, @RequestAttribute Team team) {
    store.rate(r, team.name());
  }

  @PostMapping({"/v1/chat/completions", "/console/run"})
  void handle(HttpServletRequest request, HttpServletResponse response) throws IOException {
    int length = request.getContentLength();
    if (length > 256000) throw new Failure(413, "Request too large");
    // The servlet input stream ends at the request boundary. Avoid reserving a
    // large scratch buffer for small requests, but still cap chunked bodies.
    byte[] bytes = request.getInputStream().readNBytes(length < 0 ? 256001 : length);
    if (bytes.length > 256000) throw new Failure(413, "Request too large");
    JsonNode body;
    try {
      body = JSON.readTree(bytes);
    } catch (Exception e) {
      throw new Failure(400, "Malformed JSON");
    }
    if (body == null || !body.isObject()) throw new Failure(400, "Expected a JSON object");
    Team team = (Team) request.getAttribute("team");
    if (team == null && !"/console/run".equals(request.getServletPath()))
      throw new Failure(401, "Invalid key");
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
            response,
            id,
            body.path("stream").asBoolean(false),
            body.path("stream_options").path("include_usage").asBoolean(false));
    if (call.stream) metrics.begin();
    try {
      boolean useCache =
          "true".equalsIgnoreCase(request.getHeader("X-Relay-Cache")) && privacy.count() == 0;
      boolean fallback = !"false".equalsIgnoreCase(request.getHeader("X-Relay-Fallback"));
      call.run(useCache, fallback, body.path("user").asString(""));
      // Complete the HTTP body after settlement and cache writes. Kafka metadata
      // waits and the direct database fallback must not delay the client's EOF.
      call.writer.close();
    } catch (Providers.ClientGone e) {
      call.status = 499;
      call.reason = "Client disconnected";
    } catch (RuntimeException e) {
      var failure = e instanceof Failure f ? f : new Failure(503, "Gateway dependency unavailable");
      call.status = failure.status;
      call.reason = failure.getMessage();
      if (!response.isCommitted()) Access.error(response, call.status, call.reason);
      else if (call.stream) {
        call.writer.write(
            "data: " + JSON.writeValueAsString(Access.problem(call.status, call.reason)) + "\n\n");
        call.writer.flush();
      }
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
          store.resolve(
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
    final HttpServletResponse response;
    final PrintWriter writer;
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
        HttpServletResponse res,
        String id,
        boolean stream,
        boolean includeUsage)
        throws IOException {
      this.team = team;
      this.model = model;
      requested = model;
      this.query = query;
      this.privacy = privacy;
      response = res;
      this.id = id;
      this.stream = stream;
      this.includeUsage = includeUsage;
      res.setCharacterEncoding("UTF-8");
      res.setHeader("X-Request-Id", id);
      res.setHeader("X-Relay-Prompt-Version", "" + query.version());
      res.setHeader("X-Accel-Buffering", "no");
      res.setContentType(stream ? "text/event-stream" : "application/json");
      writer = res.getWriter();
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
      response.setHeader("X-Relay-Cache", outcome);
      if (lookup != null && lookup.hit()) {
        Match hit = lookup.match();
        input = hit.input();
        output = hit.output();
        saved = model.cost(input, output);
        response.setHeader("X-Relay-Model", model.id());
        answer.append(hit.answer());
        if (stream) delta(hit.answer());
        finish();
        return;
      }
      List<Model> plan = providers.plan(model, fallback);
      for (Model next : plan) {
        model = next;
        response.setHeader("X-Relay-Model", model.id());
        usage = new Providers.Usage();
        long amount = model.cost(inputBound, query.max());
        var hold = admit(!useCache && next == requested, amount);
        try {
          providers.stream(model, query, usage, this::receive);
        } catch (Providers.ClientGone e) {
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
    private String chunkPrefix;

    void delta(String text) {
      if (text.isEmpty()) return;
      if (firstFrame) {
        firstFrame = false;
        metrics.first(System.nanoTime() - start);
        // IDs and model names are restricted to a safe ASCII alphabet. JSON-encode content
        // independently.
        chunkPrefix =
            "{\"id\":\""
                + id
                + "\",\"object\":\"chat.completion.chunk\",\"created\":"
                + created
                + ",\"model\":\""
                + model.id()
                + "\",\"choices\":[{\"index\":0,\"delta\":{\"content\":";
      }
      double estimatedCost = outcome.equals("hit") ? 0 : (cost + model.cost(input, output)) / 1e9;
      event(
          chunkPrefix
              + JSON.writeValueAsString(text)
              + "},\"finish_reason\":null}],\"relay\":{\"estimated_tokens\":"
              + (input + output)
              + ",\"estimated_cost_usd\":"
              + estimatedCost
              + "}}");
    }

    void finish() {
      var tokens =
          Map.of(
              "prompt_tokens", input, "completion_tokens", output, "total_tokens", input + output);
      if (stream) {
        delta(privacy.restore("", true));
        // Leave every content delta individually flushed. The final metadata,
        // optional usage and terminator are ready together and share one flush.
        writeFrame(
            JSON.writeValueAsString(
                envelope(
                    List.of(
                        Map.of("index", 0, "delta", Map.of(), "finish_reason", usage.finish)))));
        if (includeUsage) {
          var finalChunk = envelope(List.of());
          finalChunk.put("usage", tokens);
          finalChunk.put("relay", billing());
          writeFrame(JSON.writeValueAsString(finalChunk));
        }
        event("[DONE]");
      } else {
        var result =
            envelope(
                List.of(
                    Map.of(
                        "index",
                        0,
                        "message",
                        new Message("assistant", privacy.restore(answer.toString(), true)),
                        "finish_reason",
                        usage.finish)));
        result.put("usage", tokens);
        result.put("relay", billing());
        writer.write(JSON.writeValueAsString(result));
        writer.flush();
      }
    }

    Object billing() {
      return Map.of("cost_usd", cost / 1e9, "estimated", estimated, "cache", outcome);
    }

    Map<String, Object> envelope(List<?> choices) {
      return new LinkedHashMap<>(
          Map.of(
              "id",
              id,
              "object",
              stream ? "chat.completion.chunk" : "chat.completion",
              "created",
              created,
              "model",
              model.id(),
              "choices",
              choices));
    }

    void writeFrame(String payload) {
      writer.write("data: " + payload + "\n\n");
    }

    void event(String payload) {
      writeFrame(payload);
      if (writer.checkError()) throw new Providers.ClientGone();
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
