package dev.relay;

import static dev.relay.config.Settings.JSON;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import dev.relay.config.Settings;
import dev.relay.model.Entry;
import dev.relay.model.Failure;
import dev.relay.model.Message;
import dev.relay.model.Team;
import dev.relay.repository.Database;
import dev.relay.repository.LimitRepository;
import dev.relay.repository.RequestRepository;
import dev.relay.service.ConsoleService;
import dev.relay.service.Ingestion;
import dev.relay.service.Limits;
import dev.relay.service.Providers;
import dev.relay.service.RequestLog;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.kafka.KafkaContainer;

@Testcontainers(disabledWithoutDocker = true)
class InfrastructureTest {
  @Container
  static GenericContainer<?> redis =
      new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

  @Container
  static GenericContainer<?> pg =
      new GenericContainer<>(
              System.getenv().getOrDefault("PGVECTOR_IMAGE", "pgvector/pgvector:pg17"))
          .withEnv("POSTGRES_USER", "relay")
          .withEnv("POSTGRES_PASSWORD", "testing")
          .withExposedPorts(5432)
          .waitingFor(Wait.forLogMessage(".*ready to accept connections.*\\n", 2));

  @Container static KafkaContainer kafka = new KafkaContainer("apache/kafka-native:3.9.1");
  static ConfigurableApplicationContext context;
  static HttpServer mock;
  static String url;
  static final HttpClient client = HttpClient.newHttpClient();
  static final String key = "local-team-secret-for-testing";
  static final AtomicReference<String> lastBody = new AtomicReference<>("");
  static final CountDownLatch readFirst = new CountDownLatch(1);
  static final AtomicInteger calls = new AtomicInteger();

  @BeforeAll
  static void setup() throws Exception {
    setupWithProvider(null, 60000, StalledAnalytics.class);
  }

  static void setupWithProvider(String provider, int timeout, Class<?>... overrides)
      throws Exception {
    mock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8192);
    mock.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    mock.createContext(
        "/",
        e -> {
          String body = new String(e.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
          String path = e.getRequestURI().getPath();
          if (body.contains("first-delta-test")) {
            e.getResponseHeaders().set("Content-Type", "text/event-stream");
            e.sendResponseHeaders(200, 0);
            try (var out =
                new java.io.PrintWriter(e.getResponseBody(), true, StandardCharsets.UTF_8)) {
              out.println("data: {\"choices\":[{\"delta\":{\"content\":\"first\"}}]}\n");
              try {
                if (readFirst.await(4, TimeUnit.SECONDS)) {
                  out.println("data: {\"choices\":[{\"delta\":{\"content\":\"second\"}}]}\n");
                  out.println(
                      "data:"
                          + " {\"choices\":[],\"usage\":{\"prompt_tokens\":2,\"completion_tokens\":2}}\n");
                  out.println("data: [DONE]\n");
                }
              } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
              }
            }
            return;
          }
          if (body.contains("relay-load-fixture")) {
            BenchmarkIT.respond(e);
            return;
          }
          int code = 200;
          String result;
          if (path.equals("/api/embed")) result = "{\"embeddings\":[[1.0,0.01,0.0]]}";
          else {
            lastBody.set(body);
            calls.incrementAndGet();
            if (path.equals("/v1/chat/completions") && body.contains("retry")) {
              code = 429;
              result = "overloaded";
            } else if (path.equals("/openai/v1/chat/completions")) {
              if (!"Bearer fixture-groq".equals(e.getRequestHeaders().getFirst("Authorization")))
                code = 401;
              result =
                  """
                  data: {"choices":[{"delta":{"reasoning":"private reasoning"}}]}

                  data: {"choices":[{"delta":{"content":"Paris"},"finish_reason":"stop"}]}

                  data: {"choices":[],"usage":{"prompt_tokens":8,"completion_tokens":5}}

                  data: [DONE]

                  """;
            } else if (path.equals("/v1/messages"))
              result =
                  """
                  data: {"type":"message_start","message":{"usage":{"input_tokens":11}}}

                  data: {"type":"content_block_delta","delta":{"text":"backup"}}

                  data: {"type":"message_delta","usage":{"output_tokens":3}}

                  data: {"type":"message_stop"}

                  """;
            else if (path.startsWith("/v1beta/"))
              result =
                  """
                  data: {"candidates":[{"content":{"parts":[{"text":"gemini"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":7,"candidatesTokenCount":5,"thoughtsTokenCount":1}}

                  """;
            else if (path.equals("/api/chat"))
              result =
                  """
                  {"message":{"content":"ollama"},"done":false}
                  {"done":true,"prompt_eval_count":9,"eval_count":5}
                  """;
            else {
              String text = JSON.readTree(body).path("messages").path(0).path("content").asString();
              result =
                  "data: "
                      + JSON.writeValueAsString(
                          Map.of("choices", List.of(Map.of("delta", Map.of("content", text)))))
                      + "\n\n";
              if (!text.contains("truncate"))
                result +=
                    """
                    data: {"choices":[],"usage":{"prompt_tokens":9,"completion_tokens":6}}

                    data: [DONE]

                    """;
            }
          }
          byte[] data = result.getBytes(StandardCharsets.UTF_8);
          e.sendResponseHeaders(code, data.length);
          e.getResponseBody().write(data);
          e.close();
        });
    mock.start();
    String upstream = "http://127.0.0.1:" + mock.getAddress().getPort();
    context =
        new SpringApplicationBuilder(Relay.class)
            .sources(overrides)
            .run(
                "--server.port=0",
                "--RELAY_MODE=live",
                "--RELAY_TEAMS=[{\"name\":\"Test\",\"key\":\""
                    + key
                    + "\",\"rpm\":2000000,\"budget\":100000}]",
                "--RELAY_JWT_SECRET=signing-secret-for-test-environments-only",
                "--RELAY_OPERATOR_KEY=local-operator-credential-1",
                "--RELAY_VIEWER_KEY=local-viewer-credential-1",
                "--METRICS_KEY=local-metrics-credential-1",
                "--RELAY_ADMIN_KEY=local-administrator-test-key",
                "--DB_PASSWORD=testing",
                "--DATABASE_URL=jdbc:postgresql://"
                    + pg.getHost()
                    + ":"
                    + pg.getMappedPort(5432)
                    + "/relay",
                "--REDIS_URL=redis://" + redis.getHost() + ":" + redis.getMappedPort(6379),
                "--KAFKA_SERVERS=" + kafka.getBootstrapServers(),
                "--UPSTREAM_TIMEOUT_MS=" + timeout,
                "--OPENAI_URL=" + (provider == null ? upstream : provider),
                "--ANTHROPIC_URL=" + upstream,
                "--GROQ_URL=" + upstream,
                "--GEMINI_URL=" + upstream,
                "--OLLAMA_URL=" + upstream,
                "--OPENAI_API_KEY=test",
                "--ANTHROPIC_API_KEY=test",
                "--GROQ_API_KEY=fixture-groq",
                "--GEMINI_API_KEY=test",
                "--EMBED_URL=" + upstream);
    url = "http://localhost:" + ((WebServerApplicationContext) context).getWebServer().getPort();
  }

  @AfterAll
  static void stop() {
    if (context != null) context.close();
    if (mock != null) mock.stop(0);
  }

  @BeforeEach
  void resetProviderHealth() {
    var providers = context.getBean(Providers.class);
    for (var route : providers.routes()) providers.breaker(route.model()).reset();
  }

  HttpResponse<String> call(String model, String prompt, boolean stream) throws Exception {
    return call(model, prompt, stream, prompt.startsWith("cache"));
  }

  HttpResponse<String> call(String model, String prompt, boolean stream, boolean cache)
      throws Exception {
    String json =
        JSON.writeValueAsString(
            Map.of(
                "model",
                model,
                "messages",
                List.of(new Message("user", prompt)),
                "stream",
                stream,
                "stream_options",
                Map.of("include_usage", true)));
    return client.send(
        HttpRequest.newBuilder(URI.create(url + "/v1/chat/completions"))
            .header("Authorization", "Bearer " + key)
            .header("X-Relay-Cache", String.valueOf(cache))
            .POST(HttpRequest.BodyPublishers.ofString(json))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  static class StalledAnalytics {
    final CountDownLatch started = new CountDownLatch(1);
    final CountDownLatch resume = new CountDownLatch(1);

    @Bean
    @Primary
    RequestLog pauseLogging(Ingestion sink) {
      return entry -> {
        if ("stall-analytics".equals(entry.query().messages().getLast().content())) {
          started.countDown();
          try {
            if (!resume.await(10, TimeUnit.SECONDS))
              throw new IllegalStateException("Test timed out");
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
          }
        }
        sink.record(entry);
      };
    }
  }

  @Test
  void finishesHttpBeforeLoggingAndStillPersists() throws Exception {
    var gate = context.getBean(StalledAnalytics.class);
    HttpResponse<String> response;
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      var request = pool.submit(() -> call("gpt-4o", "stall-analytics", true));
      try {
        assertTrue(gate.started.await(15, TimeUnit.SECONDS));
        response = request.get(2, TimeUnit.SECONDS);
        assertEquals(200, response.statusCode());
        assertEquals("live", response.headers().firstValue("X-Relay-Mode").orElseThrow());
        assertTrue(response.body().contains("\"total_tokens\":15"));
        assertTrue(response.body().endsWith("data: [DONE]\n\n"));
      } finally {
        gate.resume.countDown();
      }
    }
    var id = response.headers().firstValue("X-Request-Id").orElseThrow();
    var db = context.getBean(Database.class).jdbc();
    await()
        .atMost(25, TimeUnit.SECONDS)
        .until(
            () ->
                db.queryForObject("SELECT count(*) FROM requests WHERE id=?", Integer.class, id)
                    == 1);
  }

  @Test
  void firstDeltaArrivesBeforeUpstreamCompletes() throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create(url + "/v1/chat/completions"))
            .header("Authorization", "Bearer " + key)
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    """
                    {"model":"gpt-4o","messages":[{"role":"user","content":"first-delta-test"}],"stream":true}
                    """))
            .build();
    var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
    try (var reader =
        new java.io.BufferedReader(
            new java.io.InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
      assertTrue(reader.readLine().contains("first"));
      readFirst.countDown();
      assertTrue(reader.lines().anyMatch(line -> line.contains("second")));
    }
  }

  @Test
  void preservesLargeUnicodeDeltaAndTerminalFrameOrder() throws Exception {
    String text = "नमस्ते 🌍\n\"quoted\" ".repeat(320);
    var response = call("gpt-4o", text, true);
    assertEquals(200, response.statusCode());
    var frames = response.body().lines().filter(s -> !s.isBlank()).toList();
    assertEquals(4, frames.size());
    assertTrue(frames.stream().allMatch(s -> s.startsWith("data: ")));
    assertEquals(
        text, JSON.readTree(frames.get(0).substring(6)).at("/choices/0/delta/content").asString());
    assertEquals(
        "stop",
        JSON.readTree(frames.get(1).substring(6)).at("/choices/0/finish_reason").asString());
    var usage = JSON.readTree(frames.get(2).substring(6));
    assertTrue(usage.path("choices").isEmpty());
    assertEquals(15, usage.at("/usage/total_tokens").asInt());
    assertEquals("data: [DONE]", frames.getLast());
  }

  @Test
  void acceptsChunkedRequestsAndEnforcesInputLimit() throws Exception {
    int before = calls.get();
    for (int length : List.of(32, 256001)) {
      byte[] bytes =
          JSON.writeValueAsBytes(
              Map.of(
                  "model", "gpt-4o", "messages", List.of(new Message("user", "x".repeat(length)))));
      var request =
          HttpRequest.newBuilder(URI.create(url + "/v1/chat/completions"))
              .version(HttpClient.Version.HTTP_1_1)
              .header("Authorization", "Bearer " + key)
              .POST(
                  HttpRequest.BodyPublishers.ofInputStream(
                      () -> new java.io.ByteArrayInputStream(bytes)))
              .build();
      var res = client.send(request, HttpResponse.BodyHandlers.ofString());
      assertEquals(length == 32 ? 200 : 413, res.statusCode());
    }
    assertEquals(before + 1, calls.get());
  }

  @Test
  void systemMessagesConvertedForBothNativeProviders() throws Exception {
    for (var model : List.of("claude-sonnet-4-6", "gemini-3.5-flash-lite")) {
      String payload =
          JSON.writeValueAsString(
              Map.of(
                  "model",
                  model,
                  "messages",
                  List.of(
                      new Message("system", "one"),
                      new Message("system", "two"),
                      new Message("user", "question"))));
      var request =
          HttpRequest.newBuilder(URI.create(url + "/v1/chat/completions"))
              .header("Authorization", "Bearer " + key)
              .POST(HttpRequest.BodyPublishers.ofString(payload))
              .build();
      assertEquals(200, client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode());
      var forwarded = JSON.readTree(lastBody.get());
      boolean claude = model.startsWith("claude");
      assertEquals(
          "one\ntwo",
          forwarded.at(claude ? "/system" : "/systemInstruction/parts/0/text").asString());
      assertEquals(1, forwarded.path(claude ? "messages" : "contents").size());
    }
  }

  @Test
  void fallbackOn429() throws Exception {
    var res = call("gpt-4o", "retry", true);
    assertEquals(200, res.statusCode());
    assertTrue(
        res.body().contains("backup")
            && res.body().contains("claude-sonnet")
            && res.body().contains("[DONE]"),
        res.body());
  }

  @Test
  void neverRetryAfterFirstDelta() throws Exception {
    var res = call("gpt-4o", "truncate", true);
    assertTrue(
        res.body().contains("truncate")
            && res.body().contains("error")
            && !res.body().contains("backup")
            && !res.body().contains("[DONE]"),
        res.body());
  }

  @Test
  void groqStreamsThroughTheGatewayWithExactUsageAndProviderPricing() throws Exception {
    var model = "openai/gpt-oss-20b";
    var response = call(model, "Groq fixture", true);
    assertEquals(200, response.statusCode());
    assertEquals(model, response.headers().firstValue("X-Relay-Model").orElseThrow());
    var sent = JSON.readTree(lastBody.get());
    assertEquals(model, sent.path("model").asString());
    assertEquals(512, sent.path("max_completion_tokens").asInt());
    assertFalse(sent.has("max_tokens"));
    assertTrue(sent.at("/stream_options/include_usage").asBoolean());
    assertFalse(sent.path("include_reasoning").asBoolean(true));
    assertFalse(response.body().contains("private reasoning"));
    var frames = response.body().lines().filter(s -> !s.isBlank()).toList();
    assertEquals(4, frames.size());
    assertEquals(
        "Paris",
        JSON.readTree(frames.getFirst().substring(6)).at("/choices/0/delta/content").asString());
    var usage = JSON.readTree(frames.get(2).substring(6));
    assertEquals(13, usage.at("/usage/total_tokens").asInt());
    assertEquals(0.00000316, usage.at("/relay/cost_usd").asDouble(), 1e-12);
    assertFalse(usage.at("/relay/estimated").asBoolean(true));
    assertEquals("data: [DONE]", frames.getLast());
  }

  @Test
  void nativeFormats() throws Exception {
    var gem = JSON.readTree(call("gemini-3.5-flash-lite", "test", false).body());
    assertEquals(13, gem.at("/usage/total_tokens").asInt());
    assertEquals("gemini", gem.at("/choices/0/message/content").asString());
    assertTrue(call("llama3.2", "test", true).body().contains("ollama"));
  }

  @Test
  void pgvectorSeparatesOppositeSortOrdersEvenWithIdenticalEmbeddings() throws Exception {
    // The fixture maps every input to the same vector. Cosine similarity alone would accept both.
    var asc = "How can I sort the list by date ascending?";
    var desc = "How can I sort the list by date descending?";
    int before = calls.get();
    for (String prompt : List.of(asc, desc)) {
      var res = call("gpt-4o-mini", prompt, false, true);
      assertEquals(200, res.statusCode());
      assertEquals("miss", res.headers().firstValue("X-Relay-Cache").orElseThrow());
      assertEquals(prompt, JSON.readTree(res.body()).at("/choices/0/message/content").asString());
    }
    for (String prompt : List.of(asc, desc)) {
      var res = call("gpt-4o-mini", prompt.replace("can I", "do I"), false, true);
      assertEquals("hit", res.headers().firstValue("X-Relay-Cache").orElseThrow());
      assertEquals(prompt, JSON.readTree(res.body()).at("/choices/0/message/content").asString());
    }
    assertEquals(before + 2, calls.get());
  }

  @Test
  void cacheUsesPgvectorAndSkipsProvider() throws Exception {
    var first = call("gpt-4o-mini", "cache this", false);
    assertEquals("miss", first.headers().firstValue("X-Relay-Cache").orElse(""));
    int count = calls.get();
    var hit = call("gpt-4o-mini", "cache that", false);
    assertEquals("hit", hit.headers().firstValue("X-Relay-Cache").orElse(""));
    assertEquals(count, calls.get());
    assertTrue(hit.body().contains("cache this"));
  }

  @Test
  void authenticatedAndRedactedEndToEnd() throws Exception {
    for (String path : List.of("/console/config", "/v1/models")) {
      var req = HttpRequest.newBuilder(URI.create(url + path)).GET().build();
      assertEquals(401, client.send(req, HttpResponse.BodyHandlers.ofString()).statusCode());
    }
    var res = call("gpt-4o-mini", "write to test@example.org", false);
    assertEquals(200, res.statusCode(), res.body());
    assertTrue(res.body().contains("test@example.org"));
    assertFalse(lastBody.get().contains("test@example.org"));
    String id = res.headers().firstValue("X-Request-Id").orElseThrow();
    RequestRepository store = context.getBean(RequestRepository.class);
    var db = context.getBean(Database.class).jdbc();
    await()
        .atMost(25, TimeUnit.SECONDS)
        .until(
            () ->
                db.queryForObject("SELECT count(*) FROM requests WHERE id=?", Integer.class, id)
                    == 1);
    Entry saved =
        store.logs(0, Long.MAX_VALUE, "Test", "", "", 100, 0).stream()
            .filter(e -> e.id().equals(id))
            .findFirst()
            .orElseThrow();
    assertFalse(saved.toString().contains("test@example.org"));
    assertEquals(1, saved.redactions());
    assertEquals(4950, saved.cost());
    assertNotNull(context.getBean(ConsoleService.class).stats(24, "Test"));
  }

  @Test
  void concurrentRedisLimitsAcrossClients() throws Exception {
    var first = context.getBean(Limits.class);
    var redisClient = new LimitRepository(context.getBean(Settings.class));
    var second = new Limits(redisClient);
    var team = new Team("Parallel", "unused", 1, 5);
    var accepted = new AtomicInteger();
    var rate = new AtomicInteger();
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int i = 0; i < 50; i++) {
        Limits ledger = i % 2 == 0 ? first : second;
        pool.submit(
            () -> {
              try {
                ledger.check(team);
                rate.incrementAndGet();
              } catch (Failure ignored) {
              }
              try {
                ledger.reserve(team, 100000000);
                accepted.incrementAndGet();
              } catch (Failure ignored) {
              }
            });
      }
    } finally {
      redisClient.close();
    }
    assertEquals(5, rate.get());
    assertEquals(10, accepted.get());
    assertEquals(1000000000, first.spent(team));
  }

  private HttpResponse<String> console(String path, String cookie, String body) throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create(url + path))
            .header("Content-Type", "application/json")
            .header("X-Relay-Console", "1");
    if (cookie != null) builder.header("Cookie", cookie);
    if (body != null) builder.POST(HttpRequest.BodyPublishers.ofString(body));
    return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private String signIn(String key) throws Exception {
    var res = console("/console/login", null, JSON.writeValueAsString(Map.of("key", key)));
    assertEquals(200, res.statusCode(), res.body());
    String header = res.headers().firstValue("Set-Cookie").orElseThrow();
    assertTrue(header.contains("HttpOnly") && header.contains("SameSite=Strict"));
    return header.split(";")[0];
  }

  @Test
  void viewerGetsOnlyAggregatesAndLogoutRevokes() throws Exception {
    var cookie = signIn("local-viewer-credential-1");
    var config = JSON.readTree(console("/console/config", cookie, null).body());
    assertEquals("VIEWER", config.path("role").asString());
    assertTrue(config.path("prompts").isEmpty());
    assertEquals(200, console("/console/stats", cookie, null).statusCode());
    assertEquals(403, console("/console/logs", cookie, null).statusCode());
    assertEquals(403, console("/live", cookie, null).statusCode());
    assertEquals(403, console("/console/run", cookie, "{}").statusCode());
    assertEquals(200, console("/console/logout", cookie, "{}").statusCode());
    assertEquals(401, console("/console/config", cookie, null).statusCode());
    assertEquals(401, console("/console/login", null, "{\"key\":\"unauthorized\"}").statusCode());
  }

  @Test
  void rolePermissionsForMutations() throws Exception {
    var op = signIn("local-operator-credential-1");
    assertEquals(200, console("/console/logs", op, null).statusCode());
    assertEquals(403, console("/console/threshold", op, "{\"value\":0.95}").statusCode());
    assertEquals(403, console("/console/prompts", op, "{}").statusCode());
    var admin = signIn("local-administrator-test-key");
    assertEquals(200, console("/console/threshold", admin, "{\"value\":0.95}").statusCode());
    var draft = console("/console/prompts", admin, "{\"name\":\"reply\",\"body\":\"Be direct.\"}");
    assertEquals(200, draft.statusCode());
    assertEquals(1, JSON.readTree(draft.body()).path("version").asInt());
  }

  @Test
  void authenticatedMetricsHaveNoContent() throws Exception {
    String secret = "sensitiveExample";
    var res = call("gpt-4o-mini", secret + " \"quote\"\nline", true);
    assertTrue(res.body().contains("\\\"quote\\\"\\nline"), res.body());
    assertEquals(401, console("/metrics", null, null).statusCode());
    var req =
        HttpRequest.newBuilder(URI.create(url + "/metrics"))
            .header("Authorization", "Bearer local-metrics-credential-1")
            .build();
    var metrics = client.send(req, HttpResponse.BodyHandlers.ofString());
    assertEquals(200, metrics.statusCode());
    for (var name :
        List.of(
            "relay_requests_total",
            "relay_first_token_seconds_bucket",
            "relay_budget_admission_seconds_bucket{le=\"0.015\"}",
            "relay_budget_settlement_seconds_bucket{le=\"0.015\"}",
            "relay_streams_active",
            "relay_cost_usd_total")) assertTrue(metrics.body().contains(name), name);
    assertFalse(metrics.body().contains(secret));
  }

  @Test
  void recoversMissingRedisScriptsWithoutDuplicatingCharges() throws Exception {
    // This Redis container belongs exclusively to this test class.
    var result = redis.execInContainer("redis-cli", "SCRIPT", "FLUSH");
    assertEquals(0, result.getExitCode());
    assertEquals("OK", result.getStdout().trim());
    Limits limits = context.getBean(Limits.class);
    var team = new Team("ScriptReset", "unused", 1, 2);
    var hold = limits.admit(team, 200000000);
    assertEquals(200000000, limits.spent(team));
    limits.check(team);
    assertEquals(429, assertThrows(Failure.class, () -> limits.check(team)).status);
    limits.reserve(team, 300000000);
    assertEquals(500000000, limits.spent(team));
    limits.settle(hold, 50000000);
    assertEquals(350000000, limits.spent(team));
    var second = new Team("ScriptReused", "unused", 1, 2);
    limits.admit(second, 100000000);
    assertEquals(100000000, limits.spent(second));
  }

  @Test
  void atomicAdmissionPreservesRateAndBudget() {
    var limits = context.getBean(Limits.class);
    var t = new Team("Admit", "unused", 1, 2);
    var hold = limits.admit(t, 700000000);
    assertEquals(402, assertThrows(Failure.class, () -> limits.admit(t, 500000000)).status);
    assertEquals(429, assertThrows(Failure.class, () -> limits.admit(t, 1000000)).status);
    limits.settle(hold, 5000000);
    assertEquals(5000000, limits.spent(t));
  }
}
