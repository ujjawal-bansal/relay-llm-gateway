package dev.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.net.httpserver.HttpExchange;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.kafka.KafkaContainer;

@Testcontainers
class BenchmarkIT {
  @Container static GenericContainer<?> pg = InfrastructureTest.pg;
  @Container static GenericContainer<?> redis = InfrastructureTest.redis;
  @Container static KafkaContainer kafka = InfrastructureTest.kafka;

  static void respond(HttpExchange exchange) throws IOException {
    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
    exchange.sendResponseHeaders(200, 0);
    long start = System.nanoTime();
    try (var out = new PrintWriter(exchange.getResponseBody(), true, StandardCharsets.UTF_8)) {
      for (int i = 0; i < 20; i++) {
        try {
          Thread.sleep(50);
        } catch (InterruptedException e) {
          return;
        }
        out.println("data: {\"choices\":[{\"delta\":{\"content\":\"fixture-token\"}}]}\n");
      }
      double elapsed = (System.nanoTime() - start) / 1e6;
      out.println(
          "data: {\"choices\":[{\"delta\":{\"content\":\"generation_ms=" + elapsed + "\"}}]}\n");
      out.println(
          "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":32}}\n");
      out.println("data: [DONE]\n");
    }
  }

  @Test
  void runLoad() throws Exception {
    try {
      System.setProperty("sun.net.httpserver.nodelay", "true");
      InfrastructureTest.setupWithProvider(null, 60000);
      for (boolean warmup : new boolean[] {true, false}) {
        var k6 = new ProcessBuilder("k6", "run", "-q", "load/streams.js").redirectErrorStream(true);
        k6.environment().put("RELAY_URL", InfrastructureTest.url);
        k6.environment().put("RELAY_KEY", InfrastructureTest.key);
        k6.environment().put("K6_NO_USAGE_REPORT", "true");
        if (warmup) {
          k6.environment().put("VUS", System.getenv().getOrDefault("WARMUP_VUS", "12"));
          k6.environment().put("DURATION", System.getenv().getOrDefault("WARMUP", "15s"));
          k6.environment().remove("P99_MS");
        }
        System.out.println(warmup ? "Warmup" : "Measured run");
        Process child = k6.start();
        try (var output = child.inputReader()) {
          output.lines().forEach(System.out::println);
        }
        assertEquals(0, child.waitFor());
      }
    } finally {
      InfrastructureTest.stop();
    }
  }
}
