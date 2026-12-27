package dev.relay;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class CoreTest {
  Settings demo() {
    return new Settings(new MockEnvironment());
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
    var limits = new Limits(cfg);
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
    Store store = new Store(demo());
    store.create("example", "first");
    store.create("example", "second");
    store.test(new Experiment("example", 1, 2, 100));
    assertEquals(2, store.resolve("example", 0, "u").version());
    assertEquals(1, store.resolve("example", 1, "u").version());
    store.test(new Experiment("example", 1, 2, 35));
    assertEquals(store.resolve("example", 0, "u"), store.resolve("example", 0, "u"));
    assertThrows(Failure.class, () -> store.test(new Experiment("example", 1, 3, 50)));
  }

  @Test
  void cachePartitionsByTeamModelAndContext() {
    var cfg = demo();
    var store = new Store(cfg);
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
  void sensitiveDifferencesPartitionCache() {
    assertNotEquals(SemanticCache.guards("HTTP 409"), SemanticCache.guards("HTTP 429"));
    assertNotEquals(SemanticCache.guards("30 per hour"), SemanticCache.guards("30 per day"));
    assertNotEquals(SemanticCache.guards("can"), SemanticCache.guards("can not"));
    assertNotEquals(SemanticCache.guards("before"), SemanticCache.guards("after"));
    assertEquals(
        SemanticCache.guards("Explain HTTP 429"), SemanticCache.guards("What does HTTP 429 mean?"));
  }
}
