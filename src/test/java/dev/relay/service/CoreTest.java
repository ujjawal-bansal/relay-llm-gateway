package dev.relay.service;

import static org.junit.jupiter.api.Assertions.*;

import dev.relay.config.Settings;
import dev.relay.model.Experiment;
import dev.relay.model.Failure;
import dev.relay.model.Message;
import dev.relay.model.Query;
import dev.relay.model.Team;
import dev.relay.repository.CacheRepository;
import dev.relay.repository.Database;
import dev.relay.repository.LimitRepository;
import dev.relay.repository.PromptRepository;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class CoreTest {
  Settings demo() {
    return new Settings(new MockEnvironment());
  }

  private MockEnvironment groqEnvironment() {
    return new MockEnvironment()
        .withProperty("RELAY_MODE", "live")
        .withProperty("RELAY_ADMIN_KEY", "admin-password-used-only-in-tests")
        .withProperty(
            "RELAY_TEAMS",
            "[{\"name\":\"A\",\"key\":\"test-request-key-long-enough\",\"budget\":1,\"rpm\":1}]")
        .withProperty("OPENAI_API_KEY", "unused-openai")
        .withProperty("ANTHROPIC_API_KEY", "unused-anthropic")
        .withProperty("GEMINI_API_KEY", "gemini-test")
        .withProperty("RELAY_DISABLED_PROVIDERS", "OpenAI, Anthropic");
  }

  @Test
  void groqNeverBorrowsCredentialsAndDisabledProvidersCannotBeFallbacks() {
    var env = groqEnvironment();
    var without = new Settings(env);
    assertFalse(without.enabled(without.model("openai/gpt-oss-20b")));
    var cfg = new Settings(env.withProperty("GROQ_API_KEY", "groq-test"));
    var groq = cfg.model("openai/gpt-oss-20b");
    var gemini = cfg.model("gemini-3.5-flash-lite");
    assertTrue(cfg.enabled(groq));
    assertFalse(cfg.enabled(cfg.model("gpt-4o")));
    assertFalse(cfg.enabled(cfg.model("claude-sonnet-4-6")));
    var routes = new Providers(cfg);
    try {
      assertEquals(List.of(groq, gemini), routes.plan(groq, true));
      assertEquals(List.of(gemini, groq), routes.plan(gemini, true));
      assertEquals(List.of(groq), routes.plan(groq, false));
      var request =
          routes.build(groq, new Query(List.of(new Message("user", "test")), 512, 0, "", 0));
      assertEquals("https://api.groq.com/openai/v1/chat/completions", request.uri().toString());
      assertEquals("Bearer groq-test", request.headers().firstValue("Authorization").orElseThrow());
    } finally {
      routes.close();
    }
  }

  @Test
  void groqNamespacesStayOutOfUrlPathsAndConfigTyposFailClosed() {
    for (var pair : List.of("Groq:../model", "Groq:one/two/three", "Gemini:openai/gpt-oss-20b")) {
      String[] fields = pair.split(":");
      var env =
          groqEnvironment()
              .withProperty(
                  "RELAY_MODELS",
                  """
                  [{"id":"%s","provider":"%s","input":1,"output":1}]
                  """
                      .formatted(fields[1], fields[0]));
      assertThrows(IllegalStateException.class, () -> new Settings(env));
    }
    assertThrows(
        IllegalStateException.class,
        () ->
            new Settings(
                groqEnvironment().withProperty("RELAY_DISABLED_PROVIDERS", "OpenAI,Typo")));
  }

  @Test
  void groqMetadataCountsUsageOnceAndKeepsReasoningPrivate() {
    var usage = new Providers.Usage();
    var text = new StringBuilder();
    Providers.decode(
        "Groq",
        Settings.JSON.readTree(
            """
            {"choices":[{"delta":{"reasoning":"private","content":"response"}}],"x_groq":{"usage":{"prompt_tokens":8,"completion_tokens":5}}}
            """),
        usage,
        text::append);
    assertEquals("response", text.toString());
    assertEquals(8, usage.input);
    assertEquals(5, usage.output);
    Providers.decode(
        "Groq",
        Settings.JSON.readTree(
            """
            {"choices":[],"usage":{"prompt_tokens":8,"completion_tokens":5}}
            """),
        usage,
        text::append);
    assertEquals(3160L, demo().model("openai/gpt-oss-20b").cost(usage.input, usage.output));
  }

  @Test
  void maskAndRestoreEveryBoundary() {
    for (String value :
        List.of(
            "alex+demo@example.org",
            "9876543210",
            "+91 98765 43210",
            "+1 (415) 555-1234",
            "1234 5678 9012",
            "ABCDE1234F",
            "4111-1111-1111-1111")) {
      Privacy p = new Privacy();
      String original = "Hello " + value + "!";
      String safe = p.hide(original);
      assertEquals(1, p.count(), value);
      assertFalse(safe.contains(value), value);
      for (int i = 0; i < safe.length(); i++) {
        assertEquals(
            original,
            p.restore(safe.substring(0, i), false)
                + p.restore(safe.substring(i), false)
                + p.restore("", true));
      }
    }
  }

  @Test
  void isolationAndTail() {
    Privacy a = new Privacy(), b = new Privacy();
    String safe = a.hide("a@b.org");
    b.hide("other@b.org");
    assertEquals(safe, b.restore(safe, true));
    assertEquals("partial", a.restore("partial[[", false));
    assertEquals("[[", a.restore("", true));
  }

  @Test
  void budgetReservationRefundAndCap() {
    var cfg = demo();
    var limits = new Limits(new LimitRepository(cfg));
    Team t = new Team("Test", "", 1, 1);
    var hold = limits.reserve(t, 900000000);
    assertEquals(402, assertThrows(Failure.class, () -> limits.reserve(t, 200000000)).status);
    limits.settle(hold, 100000000);
    limits.reserve(t, 900000000);
    limits.check(t);
    assertEquals(429, assertThrows(Failure.class, () -> limits.check(t)).status);
  }

  @Test
  void experimentAndVersionPinning() {
    PromptService prompts = new PromptService(new PromptRepository(new Database(demo())));
    prompts.create("example", "first");
    prompts.create("example", "second");
    prompts.saveExperiment(new Experiment("example", 1, 2, 100));
    assertEquals(2, prompts.resolve("example", 0, "u").version());
    assertEquals(1, prompts.resolve("example", 1, "u").version());
    prompts.saveExperiment(new Experiment("example", 1, 2, 35));
    assertEquals(prompts.resolve("example", 0, "u"), prompts.resolve("example", 0, "u"));
    assertThrows(Failure.class, () -> prompts.saveExperiment(new Experiment("example", 1, 3, 50)));
  }

  @Test
  void cachePartitionsByTeamModelAndContext() {
    var cfg = demo();
    var store = new CacheRepository(new Database(cfg));
    var provider = new Providers(cfg);
    try {
      var cache = new SemanticCache(store, cfg, provider);
      var q = new Query(List.of(new Message("user", "hello gateway")), 42, 0, "", 0);
      var model = cfg.models.getFirst();
      var team = cfg.teams.getFirst();
      cache.save(cache.find(team, model, q), "yes", 2, 1);
      assertTrue(cache.find(team, model, q).hit());
      assertFalse(cache.find(team, model, q, "separate-user").hit());
      assertFalse(cache.find(team, cfg.models.getLast(), q).hit());
      assertFalse(cache.find(cfg.teams.getLast(), model, q).hit());
      assertFalse(cache.find(team, model, new Query(q.messages(), 42, 0, "prompt", 2)).hit());
    } finally {
      provider.close();
    }
  }

  @Test
  void repeatedTimeoutsOpenCircuit() throws Exception {
    var http =
        com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    http.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
    http.createContext(
        "/",
        e -> {
          try {
            Thread.sleep(500);
          } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
          }
          e.close();
        });
    http.start();
    var env =
        new MockEnvironment()
            .withProperty("RELAY_MODE", "live")
            .withProperty("RELAY_ADMIN_KEY", "admin-password-used-only-in-tests")
            .withProperty(
                "RELAY_TEAMS",
                "[{\"name\":\"A\",\"key\":\"test-request-key-long-enough\",\"budget\":1,\"rpm\":1}]")
            .withProperty("OPENAI_URL", "http://127.0.0.1:" + http.getAddress().getPort())
            .withProperty("OPENAI_API_KEY", "fake")
            .withProperty("UPSTREAM_TIMEOUT_MS", "100");
    var cfg = new Settings(env);
    var providers = new Providers(cfg);
    var model = cfg.models.getFirst();
    var query = new Query(List.of(new Message("user", "test")), 16, 0, "", 0);
    try {
      for (int i = 0; i < 4; i++) {
        var error =
            assertThrows(
                Failure.class,
                () -> providers.stream(model, query, new Providers.Usage(), ignored -> {}));
        assertEquals(504, error.status);
      }
      assertEquals(
          503,
          assertThrows(
                  Failure.class,
                  () -> providers.stream(model, query, new Providers.Usage(), ignored -> {}))
              .status);
    } finally {
      http.stop(0);
      providers.close();
    }
  }

  @Test
  void noDemoKeysInLiveMode() {
    assertThrows(
        IllegalStateException.class,
        () -> new Settings(new MockEnvironment().withProperty("RELAY_MODE", "live")));
  }

  @Test
  void guardsPreserveDirectionsBoundsAndStatesWithoutMatchingSubstrings() {
    for (String[] pair :
        List.of(
            new String[] {"Sort by price ASC", "Sort by price DESC"},
            new String[] {"sort ascending", "sort descending"},
            new String[] {"oldest first", "newest first"},
            new String[] {"A-Z", "Z-A"},
            new String[] {"low to high", "high to low"},
            new String[] {"copy from New York to Rome", "copy from Rome to New York"},
            new String[] {"count > 50", "count < 50"},
            new String[] {"limit 10 GB", "limit 10 MB"},
            new String[] {"deliver on weekdays", "deliver on weekends"},
            new String[] {"pickup on Monday", "pickup on Friday"},
            new String[] {"grant access", "revoke access"},
            new String[] {"turn on notifications", "turn off notifications"},
            new String[] {"view public tickets", "view private tickets"},
            new String[] {"export CSV", "export PDF"})) {
      assertNotEquals(SemanticCache.guards(pair[0]), SemanticCache.guards(pair[1]), pair[0]);
    }
    assertEquals(List.of("descending"), SemanticCache.guards("Please sort DESCENDING."));
    assertEquals(List.of(), SemanticCache.guards("The mascot descends on a platform."));
    assertEquals(
        SemanticCache.guards("How can I sort dates ascending?"),
        SemanticCache.guards("Please sort these dates ascending."));
  }

  @Test
  void sensitiveDifferencesPartitionCache() {
    assertNotEquals(SemanticCache.guards("HTTP 409"), SemanticCache.guards("HTTP 429"));
    assertNotEquals(SemanticCache.guards("30 per hour"), SemanticCache.guards("30 per day"));
    assertNotEquals(SemanticCache.guards("can"), SemanticCache.guards("can not"));
    assertNotEquals(SemanticCache.guards("before"), SemanticCache.guards("after"));
    assertEquals(
        SemanticCache.guards("Explain HTTP 429"), SemanticCache.guards("What does HTTP 429 mean?"));
  }
}
