package dev.relay.service;

import static dev.relay.config.Settings.JSON;

import dev.relay.config.Settings;
import dev.relay.model.ClientGone;
import dev.relay.model.Failure;
import dev.relay.model.Message;
import dev.relay.model.Model;
import dev.relay.model.Query;
import dev.relay.model.Route;
import io.github.resilience4j.circuitbreaker.*;
import jakarta.annotation.PreDestroy;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

@Service
public class Providers {
  final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
  private final ScheduledThreadPoolExecutor timeouts =
      new ScheduledThreadPoolExecutor(2, Thread.ofVirtual().factory());
  private final Map<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();
  private final Map<String, AtomicInteger> health = new ConcurrentHashMap<>();
  private final Settings settings;
  private final int timeout;
  private final List<Model> fallbackModels;

  Providers(Settings settings) {
    this.settings = settings;
    var allowed =
        Arrays.asList(
            settings.get("FALLBACK_PROVIDERS", "Anthropic,OpenAI,Groq,Gemini,Ollama").split(","));
    fallbackModels =
        settings.models.stream()
            .filter(settings::enabled)
            .filter(m -> allowed.contains(m.provider()))
            .toList();
    timeouts.setRemoveOnCancelPolicy(true);
    timeout = Integer.parseInt(settings.get("UPSTREAM_TIMEOUT_MS", "60000"));
  }

  @PreDestroy
  void close() {
    timeouts.shutdownNow();
    http.shutdownNow();
  }

  public CircuitBreaker breaker(Model m) {
    return breakers.computeIfAbsent(
        m.provider(),
        p ->
            CircuitBreaker.of(
                p,
                CircuitBreakerConfig.custom()
                    .slidingWindowSize(12)
                    .minimumNumberOfCalls(4)
                    .failureRateThreshold(50)
                    .waitDurationInOpenState(Duration.ofSeconds(30))
                    .permittedNumberOfCallsInHalfOpenState(2)
                    .build()));
  }

  private AtomicInteger health(Model m) {
    return health.computeIfAbsent(m.provider(), p -> new AtomicInteger(100));
  }

  public List<Route> routes() {
    return settings.models.stream()
        .map(m -> new Route(m, settings.enabled(m), health(m).get(), breaker(m).getState().name()))
        .toList();
  }

  List<Model> plan(Model primary, boolean fallback) {
    if (!fallback) return List.of(primary);
    // Catalog order breaks ties. Read each live health score exactly once per candidate.
    Model best = null;
    int bestScore = -1;
    for (Model candidate : fallbackModels) {
      if (primary.provider().equals(candidate.provider())) continue;
      int score = health(candidate).get();
      if (score > bestScore) {
        bestScore = score;
        best = candidate;
      }
    }
    return best == null ? List.of(primary) : List.of(primary, best);
  }

  static class Usage {
    int input = -1, output = -1;
    String finish = "stop";
    boolean done;

    void update(JsonNode n, String in, String out) {
      input = n.path(in).asInt(input);
      output = n.path(out).asInt(output);
    }
  }

  void stream(Model m, Query q, Usage usage, Consumer<String> send) {
    var cb = breaker(m);
    if (!cb.tryAcquirePermission()) throw new Failure(503, "Circuit open");
    long start = System.nanoTime();
    try {
      if (settings.demo || m == Settings.SIMULATOR) simulate(m, q, send);
      else request(m, q, usage, send);
      cb.onSuccess(System.nanoTime() - start, TimeUnit.NANOSECONDS);
      health(m).updateAndGet(v -> Math.min(100, v + 4));
    } catch (ClientGone e) {
      cb.releasePermission();
      throw e;
    } catch (Exception e) {
      Failure f =
          switch (e) {
            case Failure x -> x;
            case HttpTimeoutException t -> new Failure(504, "Upstream timed out");
            default -> new Failure(502, "Provider stream interrupted");
          };
      if (f.status == 429 || f.status >= 500) {
        cb.onError(System.nanoTime() - start, TimeUnit.NANOSECONDS, f);
        health(m).updateAndGet(v -> Math.max(0, v - 25));
      } else cb.releasePermission();
      throw f;
    }
  }

  private void simulate(Model m, Query q, Consumer<String> send) throws InterruptedException {
    String prompt = q.messages().getLast().content();
    String answer = "Simulated reply from " + m.id() + ". You asked: " + prompt;
    if (m != Settings.SIMULATOR && prompt.toLowerCase(Locale.ROOT).contains("gateway"))
      answer =
          "An LLM gateway routes requests to multiple models through one API. It can enforce a team"
              + " budget, redact sensitive data, and switch providers when a request fails.";
    answer = answer.substring(0, Math.min(answer.length(), q.max() * 4));
    for (String word : answer.split("(?<=\\s)")) {
      Thread.sleep(32);
      send.accept(word);
    }
  }

  HttpRequest build(Model model, Query q) {
    String provider = model.provider();
    var b =
        HttpRequest.newBuilder()
            .timeout(Duration.ofMillis(timeout))
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream, application/x-ndjson");
    String key = settings.key(provider);
    String path;
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("model", model.id());
    body.put("messages", q.messages());
    body.put("stream", true);
    body.put("temperature", q.temperature());
    body.put("max_tokens", q.max());
    List<Message> chat = new ArrayList<>();
    StringJoiner system = new StringJoiner("\n");
    if (provider.equals("Anthropic") || provider.equals("Gemini")) {
      for (Message message : q.messages()) {
        if (message.role().equals("system")) system.add(message.content());
        else chat.add(message);
      }
    }
    switch (provider) {
      case "OpenAI", "Groq" -> {
        if (provider.equals("Groq")) {
          path = "/openai/v1/chat/completions";
          body.remove("max_tokens");
          body.put("max_completion_tokens", q.max());
          if (model.id().startsWith("openai/gpt-oss-")) {
            body.put("reasoning_effort", "low");
            body.put("include_reasoning", false);
          }
        } else path = "/v1/chat/completions";
        b.header("Authorization", "Bearer " + key);
        body.put("stream_options", Map.of("include_usage", true));
      }
      case "Anthropic" -> {
        path = "/v1/messages";
        b.header("x-api-key", key).header("anthropic-version", "2023-06-01");
        if (system.length() > 0) body.put("system", system.toString());
        body.put("messages", chat);
      }
      case "Gemini" -> {
        path = "/v1beta/models/" + model.id() + ":streamGenerateContent?alt=sse";
        b.header("x-goog-api-key", key);
        body.clear();
        if (system.length() > 0)
          body.put(
              "systemInstruction", Map.of("parts", List.of(Map.of("text", system.toString()))));
        body.put(
            "contents",
            chat.stream()
                .map(
                    t ->
                        Map.of(
                            "role",
                            t.role().equals("assistant") ? "model" : "user",
                            "parts",
                            List.of(Map.of("text", t.content()))))
                .toList());
        body.put(
            "generationConfig", Map.of("temperature", q.temperature(), "maxOutputTokens", q.max()));
      }
      default -> {
        path = "/api/chat";
        if (!key.isEmpty()) b.header("Authorization", "Bearer " + key);
        body =
            Map.of(
                "model",
                model.id(),
                "messages",
                q.messages(),
                "stream",
                true,
                "options",
                Map.of("temperature", q.temperature(), "num_predict", q.max()));
      }
    }
    URI endpoint = URI.create(settings.url(provider) + path);
    // Local HTTP endpoints typically speak HTTP/1.1. Avoid an h2c upgrade
    // on every new connection. HTTPS still negotiates HTTP/2 through ALPN.
    if ("http".equalsIgnoreCase(endpoint.getScheme())) b.version(HttpClient.Version.HTTP_1_1);
    return b.uri(endpoint)
        .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
        .build();
  }

  private void request(Model model, Query q, Usage usage, Consumer<String> send) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
    HttpResponse<InputStream> res =
        http.send(build(model, q), HttpResponse.BodyHandlers.ofInputStream());
    try (InputStream stream = res.body()) {
      int status = res.statusCode();
      long remaining = Math.max(0, deadline - System.nanoTime());
      // An upstream rejection must not block fallback on an unfinished error body.
      if (status != 200) remaining = Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(500));
      var timer =
          timeouts.schedule(
              () -> {
                try {
                  stream.close();
                } catch (IOException ignored) {
                }
              },
              remaining,
              TimeUnit.NANOSECONDS);
      try {
        if (status != 200) {
          String message = "Provider returned " + status + rejectionCategory(status, stream);
          throw new Failure(status == 408 ? 504 : status >= 400 ? status : 502, message);
        }
        // Most provider frames are short. A smaller initial character buffer
        // also handles long lines while reducing memory held by idle streams.
        var reader =
            new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8), 1024);
        String line;
        while ((line = reader.readLine()) != null) {
          if (line.startsWith("data:")) line = line.substring(5).trim();
          else if (!model.provider().equals("Ollama") || line.isBlank()) continue;
          if (line.equals("[DONE]")) {
            usage.done = true;
            break;
          }
          if (line.isBlank()) continue;
          decode(model.provider(), JSON.readTree(line), usage, send);
          if (usage.done && !model.provider().equals("Gemini")) break;
        }
        if (!usage.done) throw new IOException("Truncated stream");
      } catch (IOException e) {
        if (System.nanoTime() >= deadline) throw new HttpTimeoutException("Stream expired");
        throw e;
      } finally {
        timer.cancel(false);
      }
    }
  }

  // Never send a provider's raw error, request ID, key fragment or prompt to logs or clients.
  // Return only a fixed category. Unknown, incomplete or oversized responses keep the HTTP status.
  static String rejectionCategory(int status, InputStream stream) {
    if (status != 400 && status != 429) return "";
    try {
      byte[] body = stream.readNBytes(8193);
      if (body.length > 8192) return "";
      JsonNode error = JSON.readTree(body).path("error");
      String code = error.path("code").asString("");
      String type = error.path("type").asString("");
      String message = error.path("message").asString("").toLowerCase(Locale.ROOT);
      if (code.equals("insufficient_quota") || type.equals("insufficient_quota"))
        return " (insufficient_quota)";
      if (message.contains("credit balance is too low") || message.contains("insufficient credits"))
        return " (insufficient_credits)";
      if (type.equals("billing_error") || code.equals("billing_hard_limit_reached"))
        return " (billing_error)";
      if (code.equals("rate_limit_exceeded") || type.equals("rate_limit_error"))
        return " (rate_limit_exceeded)";
      if (code.equals("unsupported_parameter") || message.contains("not supported for this model"))
        return " (unsupported_parameter)";
      if (type.equals("invalid_request_error")) return " (invalid_request)";
    } catch (IOException | RuntimeException ignored) {
      // The response status stays authoritative when the body cannot be read.
    }
    return "";
  }

  static void decode(String provider, JsonNode node, Usage u, Consumer<String> send) {
    if (node.has("error")) throw new Failure(502, "Upstream error");
    String text = "", finish = "";
    switch (provider) {
      case "OpenAI", "Groq" -> {
        JsonNode choice = node.path("choices").path(0);
        text = choice.path("delta").path("content").asString("");
        finish = choice.path("finish_reason").asString("");
        if (provider.equals("Groq"))
          u.update(node.path("x_groq").path("usage"), "prompt_tokens", "completion_tokens");
        u.update(node.path("usage"), "prompt_tokens", "completion_tokens");
      }
      case "Anthropic" -> {
        text = node.path("delta").path("text").asString("");
        finish = node.path("delta").path("stop_reason").asString("");
        u.update(node.path("message").path("usage"), "input_tokens", "output_tokens");
        u.update(node.path("usage"), "input_tokens", "output_tokens");
        u.done = "message_stop".equals(node.path("type").asString(""));
      }
      case "Gemini" -> {
        JsonNode candidate = node.path("candidates").path(0);
        for (JsonNode p : candidate.path("content").path("parts"))
          if (!p.path("thought").asBoolean(false)) text += p.path("text").asString("");
        finish = candidate.path("finishReason").asString("");
        JsonNode meta = node.path("usageMetadata");
        u.update(meta, "promptTokenCount", "candidatesTokenCount");
        if (meta.has("candidatesTokenCount")) u.output += meta.path("thoughtsTokenCount").asInt(0);
        u.done |= !finish.isEmpty();
      }
      default -> {
        text = node.path("message").path("content").asString("");
        finish = node.path("done_reason").asString("");
        u.update(node, "prompt_eval_count", "eval_count");
        u.done = node.path("done").asBoolean(false);
      }
    }
    switch (finish) {
      case "length", "max_tokens", "MAX_TOKENS" -> u.finish = "length";
      case "content_filter", "SAFETY", "BLOCKLIST", "recitation", "RECITATION" ->
          u.finish = "content_filter";
    }
    if (!text.isEmpty()) send.accept(text);
  }
}
