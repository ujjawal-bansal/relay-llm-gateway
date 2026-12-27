package dev.relay.service;

import dev.relay.model.Entry;
import io.micrometer.core.instrument.*;
import io.micrometer.core.instrument.Timer;
import io.micrometer.prometheusmetrics.*;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Service;

@Service
public class Metrics {
  private final PrometheusMeterRegistry registry =
      new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
  private final AtomicInteger active = registry.gauge("relay.streams.active", new AtomicInteger());
  private final Timer latency = timer("relay.request.duration"), ttft = timer("relay.first.token");
  private final Timer admission = timer("relay.budget.admission");
  private final Timer settlement = timer("relay.budget.settlement");
  private final ConcurrentMap<String, Counter> counters = new ConcurrentHashMap<>();

  private Timer timer(String name) {
    return Timer.builder(name)
        .serviceLevelObjectives(
            Duration.ofMillis(1),
            Duration.ofMillis(2),
            Duration.ofMillis(5),
            Duration.ofMillis(10),
            Duration.ofMillis(15),
            Duration.ofMillis(50),
            Duration.ofMillis(100),
            Duration.ofMillis(250),
            Duration.ofMillis(500),
            Duration.ofSeconds(1),
            Duration.ofSeconds(2),
            Duration.ofSeconds(5),
            Duration.ofSeconds(15),
            Duration.ofSeconds(30),
            Duration.ofSeconds(60),
            Duration.ofSeconds(120))
        .register(registry);
  }

  private Counter counter(String name, String... tags) {
    return counters.computeIfAbsent(
        name + String.join("/", tags), k -> registry.counter(name, tags));
  }

  void begin() {
    active.incrementAndGet();
  }

  void first(long duration) {
    ttft.record(duration, TimeUnit.NANOSECONDS);
  }

  void admission(long duration) {
    admission.record(duration, TimeUnit.NANOSECONDS);
  }

  void settlement(long duration) {
    settlement.record(duration, TimeUnit.NANOSECONDS);
  }

  void complete(Entry e, boolean stream, boolean fallback) {
    if (stream) active.decrementAndGet();
    latency.record(e.latency(), TimeUnit.MILLISECONDS);
    counter("relay.requests", "model", e.model(), "status", String.valueOf(e.status() / 100) + "xx")
        .increment();
    counter("relay.cost.usd", "team", e.team(), "model", e.model()).increment(e.cost() / 1e9);
    counter("relay.cache", "outcome", e.cache()).increment();
    counter("relay.redactions").increment(e.redactions());
    if (fallback) counter("relay.fallbacks").increment();
  }

  public String scrape() {
    return registry.scrape();
  }

  @PreDestroy
  void close() {
    registry.close();
  }
}
