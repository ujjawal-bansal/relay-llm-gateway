package dev.relay.service;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import dev.relay.config.Settings;
import dev.relay.model.Failure;
import dev.relay.model.Message;
import dev.relay.model.Model;
import dev.relay.model.Query;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.mock.env.MockEnvironment;

@Isolated("The HTTPS fixture temporarily installs its own TLS context")
@Timeout(15)
class TransportTest {
  private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
  private final CountDownLatch release = new CountDownLatch(1);
  private final AtomicInteger received = new AtomicInteger();
  private final Query input = new Query(List.of(new Message("user", "test")), 16, 0, "", 0);
  private HttpServer server;
  private Providers provider;
  private Model model;

  @BeforeEach
  void setup() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.setExecutor(workers);
  }

  private void start(int timeout) {
    server.start();
    connect(timeout);
  }

  private void connect(int timeout) {
    var scheme = server instanceof HttpsServer ? "https" : "http";
    var settings =
        new Settings(
            new MockEnvironment()
                .withProperty("RELAY_MODE", "live")
                .withProperty("RELAY_ADMIN_KEY", "admin-password-used-only-in-tests")
                .withProperty(
                    "RELAY_TEAMS",
                    "[{\"name\":\"A\",\"key\":\"test-request-key-long-enough\",\"budget\":1,\"rpm\":1}]")
                .withProperty(
                    "OPENAI_URL", scheme + "://127.0.0.1:" + server.getAddress().getPort())
                .withProperty("OPENAI_API_KEY", "fake")
                .withProperty("UPSTREAM_TIMEOUT_MS", Integer.toString(timeout)));
    provider = new Providers(settings);
    model = settings.model("gpt-4o");
  }

  @AfterEach
  void stop() {
    release.countDown();
    server.stop(0);
    if (provider != null) provider.close();
    workers.shutdownNow();
  }

  private void holdOpen(boolean completed) {
    server.createContext(
        "/",
        exchange -> {
          received.incrementAndGet();
          exchange.getRequestBody().readAllBytes();
          exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
          exchange.sendResponseHeaders(200, 0);
          try (var out = exchange.getResponseBody()) {
            out.write(
                "data: {\"choices\":[{\"delta\":{\"content\":\"first\"}}]}\n\n".getBytes(UTF_8));
            if (completed) out.write("data: [DONE]\n\n".getBytes(UTF_8));
            out.flush();
            release.await(8, TimeUnit.SECONDS);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });
  }

  @Test
  void terminalMarkerCompletesWhileProviderStillHoldsSocket() throws Exception {
    holdOpen(true);
    start(7000);
    var result =
        workers.submit(
            () -> {
              var text = new StringBuilder();
              provider.stream(model, input, new Providers.Usage(), text::append);
              return text.toString();
            });
    assertEquals("first", result.get(3, TimeUnit.SECONDS));
    assertEquals(1, received.get());
  }

  @Test
  void stalledBodyExpiresAfterFirstDelta() {
    holdOpen(false);
    start(1000);
    var text = new StringBuilder();
    var failure =
        assertThrows(
            Failure.class,
            () -> provider.stream(model, input, new Providers.Usage(), text::append));
    assertEquals(504, failure.status);
    assertEquals("first", text.toString());
    assertEquals(1, received.get());
  }

  @Test
  void quotaRejectionDisclosesOnlyAStableCategory() {
    server.createContext(
        "/",
        exchange -> {
          exchange.getRequestBody().readAllBytes();
          var body =
              """
              {"error":{"message":"private prompt and account","code":"insufficient_quota"}}
              """
                  .getBytes(UTF_8);
          exchange.sendResponseHeaders(429, body.length);
          try (var out = exchange.getResponseBody()) {
            out.write(body);
          }
        });
    start(5000);
    var failure =
        assertThrows(
            Failure.class,
            () -> provider.stream(model, input, new Providers.Usage(), ignored -> {}));
    assertEquals(429, failure.status);
    assertEquals("Provider returned 429 (insufficient_quota)", failure.getMessage());
  }

  @Test
  void rejectionBodyIsBoundedAndNeverReflected() {
    String credits =
        """
        {"error":{"type":"invalid_request_error","message":"Your credit balance is too low to access this API. Private details."}}
        """;
    assertEquals(
        " (insufficient_credits)",
        Providers.rejectionCategory(400, new ByteArrayInputStream(credits.getBytes(UTF_8))));
    String rate =
        """
        {"error":{"code":"rate_limit_exceeded"}}
        """;
    assertEquals(
        " (rate_limit_exceeded)",
        Providers.rejectionCategory(429, new ByteArrayInputStream(rate.getBytes(UTF_8))));
    for (String invalid :
        List.of("not json", "{\"error\":{\"code\":\"private\"}}", credits + " ".repeat(8192))) {
      assertEquals(
          "", Providers.rejectionCategory(400, new ByteArrayInputStream(invalid.getBytes(UTF_8))));
    }
  }

  @Test
  void redirectsDoNotSendAnotherProviderRequest() {
    server.createContext(
        "/",
        exchange -> {
          received.incrementAndGet();
          exchange.getRequestBody().readAllBytes();
          exchange.getResponseHeaders().add("Location", "/redirected");
          exchange.sendResponseHeaders(307, -1);
          exchange.close();
        });
    start(3000);
    var failure =
        assertThrows(
            Failure.class,
            () -> provider.stream(model, input, new Providers.Usage(), ignored -> {}));
    assertEquals(502, failure.status);
    assertEquals(1, received.get());
  }

  @Test
  void httpsRequiresTrustAndStreamsWithALocalTrustStore(@TempDir Path directory) throws Exception {
    // Generate a one-day certificate for this test only. Use the JDK's normal
    // trust manager and leave hostname verification enabled.
    var store = directory.resolve("localhost.p12");
    var password = "temporary-test-password";
    var process =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair",
                "-alias",
                "loopback",
                "-dname",
                "CN=localhost",
                "-ext",
                "SAN=ip:127.0.0.1",
                "-keyalg",
                "EC",
                "-validity",
                "1",
                "-storetype",
                "PKCS12",
                "-keystore",
                store.toString(),
                "-storepass",
                password)
            .redirectErrorStream(true)
            .start();
    try {
      assertTrue(process.waitFor(8, TimeUnit.SECONDS));
      assertEquals(
          0, process.exitValue(), new String(process.getInputStream().readAllBytes(), UTF_8));
    } finally {
      process.destroyForcibly();
    }
    var keys = KeyStore.getInstance(store.toFile(), password.toCharArray());
    var km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    km.init(keys, password.toCharArray());
    var tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    tm.init(keys);
    var tls = SSLContext.getInstance("TLS");
    tls.init(km.getKeyManagers(), tm.getTrustManagers(), null);

    server.stop(0);
    var secure = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    secure.setHttpsConfigurator(new HttpsConfigurator(tls));
    secure.setExecutor(workers);
    server = secure;
    holdOpen(true);
    start(4000);
    var failure =
        assertThrows(
            Failure.class,
            () -> provider.stream(model, input, new Providers.Usage(), ignored -> {}));
    assertEquals(502, failure.status);
    assertEquals(0, received.get());
    provider.close();
    var original = SSLContext.getDefault();
    try {
      SSLContext.setDefault(tls);
      connect(4000);
    } finally {
      SSLContext.setDefault(original);
    }
    var text = new StringBuilder();
    provider.stream(model, input, new Providers.Usage(), text::append);
    assertEquals("first", text.toString());
    assertEquals(1, received.get());
  }
}
