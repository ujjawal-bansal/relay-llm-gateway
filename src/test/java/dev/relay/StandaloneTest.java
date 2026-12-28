package dev.relay;

import static dev.relay.config.Settings.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import dev.relay.config.Settings;
import dev.relay.repository.LimitRepository;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.mock.env.MockEnvironment;

/** Uses the actual servlet filter, session cookies and upstream HTTP transport without Docker. */
class StandaloneTest {
  private static final String TEAM = "local-team-test-credential-only";
  private static final String ADMIN = "local-administrator-test-key";
  private String base;
  private final HttpClient client = HttpClient.newHttpClient();

  private ConfigurableApplicationContext start(String upstream, int rpm) {
    var context =
        new SpringApplicationBuilder(Relay.class)
            .run(
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--RELAY_MODE=standalone",
                "--RENDER=true",
                "--RELAY_SHOW_PUBLIC_DEMO=true",
                "--RELAY_SECURE_COOKIES=true",
                "--RELAY_JWT_SECRET=signing-secret-for-test-environments-only",
                "--RELAY_ADMIN_KEY=" + ADMIN,
                "--RELAY_TEAMS="
                    + JSON.writeValueAsString(
                        List.of(Map.of("name", "Test", "key", TEAM, "budget", 0.25, "rpm", rpm))),
                "--RELAY_DISABLED_PROVIDERS=OpenAI,Anthropic,Ollama",
                "--GROQ_URL=" + upstream,
                "--GEMINI_URL=" + upstream,
                "--GROQ_API_KEY=" + (upstream.isEmpty() ? "" : "test-groq"),
                "--GEMINI_API_KEY=" + (upstream.isEmpty() ? "" : "test-gemini"));
    base = "http://127.0.0.1:" + ((WebServerApplicationContext) context).getWebServer().getPort();
    return context;
  }

  private HttpResponse<String> send(String path, String body, String... headers) throws Exception {
    var builder =
        HttpRequest.newBuilder(URI.create(base + path))
            .header("Content-Type", "application/json")
            .header("X-Relay-Console", "1");
    if (headers.length > 0) builder.headers(headers);
    if (body != null) builder.POST(HttpRequest.BodyPublishers.ofString(body));
    return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> chat(String model) throws Exception {
    return send(
        "/v1/chat/completions",
        JSON.writeValueAsString(
            Map.of(
                "model",
                model,
                "messages",
                List.of(Map.of("role", "user", "content", "Test stream")),
                "stream",
                true,
                "max_tokens",
                32)),
        "Authorization",
        "Bearer " + TEAM);
  }

  @Test
  void rejectOpenDemoOrMissingAuthOnRender() {
    assertThrows(
        IllegalStateException.class,
        () -> new Settings(new MockEnvironment().withProperty("RENDER", "true")));
    assertThrows(
        IllegalStateException.class,
        () -> new Settings(new MockEnvironment().withProperty("RELAY_MODE", "standalone")));
  }

  @Test
  void authenticatedProbeAndRevocableSession() throws Exception {
    try (var app = start("", 1)) {
      assertEquals(200, send("/healthz", null).statusCode());
      assertEquals(
          "1",
          send("/console/config", null).headers().firstValue("X-Relay-Public-Demo").orElseThrow());
      assertEquals(413, send("/console/login", "x".repeat(4097)).statusCode());
      assertEquals(400, send("/console/login", "{").statusCode());
      for (String path :
          List.of("/v1/models", "/console/config", "/console/logs", "/metrics", "/live"))
        assertEquals(401, send(path, null).statusCode(), path);
      assertEquals(401, send("/v1/models", null, "Authorization", "Bearer demo").statusCode());
      assertEquals(401, send("/v1/models", null, "Authorization", "Bearer " + ADMIN).statusCode());
      assertEquals(401, send("/console/login", "{\"key\":\"demo\"}").statusCode());
      var login = send("/console/login", JSON.writeValueAsString(Map.of("key", ADMIN)));
      assertEquals(200, login.statusCode());
      String cookie = login.headers().firstValue("Set-Cookie").orElseThrow();
      assertTrue(
          cookie.contains("Secure")
              && cookie.contains("HttpOnly")
              && cookie.contains("SameSite=Strict"));
      String sid = cookie.split(";")[0];
      var config = send("/console/config", null, "Cookie", sid);
      assertEquals(200, config.statusCode());
      var data = JSON.readTree(config.body());
      assertTrue(data.path("standalone").asBoolean());
      assertFalse(data.path("demo").asBoolean());
      assertFalse(config.body().contains(TEAM) || config.body().contains(ADMIN));
      assertEquals(
          "relay-simulator", data.path("models").get(0).path("model").path("id").asString());
      assertEquals(400, chat("openai/gpt-oss-20b").statusCode());
      var stream = chat("relay-simulator");
      assertEquals(200, stream.statusCode());
      assertTrue(stream.body().contains("Simulated") && stream.body().contains("data: [DONE]"));
      assertEquals(429, chat("relay-simulator").statusCode());
      assertEquals(200, send("/console/logout", "{}", "Cookie", sid).statusCode());
      assertEquals(401, send("/console/config", null, "Cookie", sid).statusCode());
      for (int i = 0; i < 10; i++) assertEquals(401, send("/console/login", "{}").statusCode());
      assertEquals(429, send("/console/login", "{}").statusCode());
      var repo = app.getBean(LimitRepository.class);
      repo.registerSession("expired", "ADMIN", 0);
      assertFalse(repo.activeSession("expired", "ADMIN"));
    }
  }

  @Test
  void groqAndGeminiUseUpstreamTransportAndReplaceSimulator() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          try (exchange) {
            exchange.getRequestBody().readAllBytes();
            String result =
                exchange.getRequestURI().getPath().startsWith("/openai/")
                    ? """
                    data: {"choices":[{"delta":{"content":"first-provider"},"finish_reason":"stop"}]}

                    data: {"choices":[],"usage":{"prompt_tokens":5,"completion_tokens":2}}

                    data: [DONE]

                    """
                    : """
                    data: {"candidates":[{"content":{"parts":[{"text":"second-provider"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":7,"candidatesTokenCount":5}}

                    """;
            var bytes = result.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
          }
        });
    server.start();
    try (var app = start("http://127.0.0.1:" + server.getAddress().getPort(), 10)) {
      var models = send("/v1/models", null, "Authorization", "Bearer " + TEAM);
      assertEquals(2, JSON.readTree(models.body()).path("data").size());
      assertEquals(400, chat("relay-simulator").statusCode());
      assertTrue(chat("openai/gpt-oss-20b").body().contains("first-provider"));
      assertTrue(chat("gemini-3.5-flash-lite").body().contains("second-provider"));
      assertTrue(
          app.getBean(dev.relay.service.Limits.class)
                  .spent(app.getBean(Settings.class).team("Test"))
              > 0);
    } finally {
      server.stop(0);
    }
  }

  @AfterEach
  void close() {
    client.close();
  }
}
