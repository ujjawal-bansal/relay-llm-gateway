package dev.relay;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.relay.config.Settings;
import dev.relay.repository.Database;
import dev.relay.service.Limits;
import java.time.Duration;
import org.junit.jupiter.api.*;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.kafka.KafkaContainer;

@Testcontainers
class CapacityIT {
  @Container static GenericContainer<?> pg = InfrastructureTest.pg;
  @Container static GenericContainer<?> redis = InfrastructureTest.redis;
  @Container static KafkaContainer kafka = InfrastructureTest.kafka;

  @Test
  @Timeout(320)
  void measureOpenStreams() throws Exception {
    var probe = new ProcessBuilder("node", "load/concurrent.mjs").redirectErrorStream(true).start();
    try (var lines = probe.inputReader()) {
      var endpoint = lines.readLine();
      if (endpoint == null || !endpoint.matches("http://127[.]0[.]0[.]1:[0-9]+"))
        throw new IllegalStateException("Could not start local provider: " + endpoint);
      InfrastructureTest.setupWithProvider(endpoint, 240000);
      try (var writer = probe.outputWriter()) {
        writer.write(
            Settings.JSON.writeValueAsString(
                    java.util.Map.of(
                        "base",
                        InfrastructureTest.url,
                        "key",
                        InfrastructureTest.key,
                        "metrics",
                        "local-metrics-credential-1"))
                + "\n");
      }
      boolean complete = false;
      for (String line; (line = lines.readLine()) != null; ) {
        System.out.println(line);
        if (line.startsWith("Completed ")) complete = true;
      }
      int result = probe.waitFor();
      // Check durability outside the timed workload, including runs rejected by the p99 gate.
      if (complete) verifyAccounting();
      assertEquals(0, result);
      assertTrue(complete, "Missing stream completion report");
    } finally {
      probe.destroyForcibly();
      InfrastructureTest.stop();
    }
  }

  private void verifyAccounting() {
    var ctx = InfrastructureTest.context;
    var cfg = ctx.getBean(Settings.class);
    var db = ctx.getBean(Database.class).jdbc();
    long expected =
        Long.parseLong(System.getenv().getOrDefault("STREAMS", "5000"))
            + Long.parseLong(System.getenv().getOrDefault("WARMUP_STREAMS", "0"));
    // Every response from this fixture reports four input and three output tokens.
    long cost = cfg.model("gpt-4o").cost(4, 3);
    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () ->
                assertEquals(
                    expected,
                    db.queryForObject(
                        "SELECT count(*) FROM requests WHERE status=200 AND team='Test' AND"
                            + " model='gpt-4o' AND cost=?",
                        Long.class,
                        cost)));
    assertEquals(expected, db.queryForObject("SELECT count(*) FROM requests", Long.class));
    assertEquals(expected * cost, ctx.getBean(Limits.class).spent(cfg.team("Test")));
    System.out.printf(
        "Verified %d persisted requests including warmup, Redis and PostgreSQL both %d"
            + " nanodollars%n",
        expected, expected * cost);
  }
}
