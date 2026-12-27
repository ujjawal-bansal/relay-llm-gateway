package dev.relay.controller;

import dev.relay.service.Metrics;
import org.springframework.web.bind.annotation.*;

@RestController
class MetricsController {
  private final Metrics metrics;

  MetricsController(Metrics metrics) {
    this.metrics = metrics;
  }

  @GetMapping(value = "/metrics", produces = "text/plain;version=0.0.4;charset=utf-8")
  String scrape() {
    return metrics.scrape();
  }

  @GetMapping("/healthz")
  java.util.Map<String, String> health() {
    return java.util.Map.of("status", "up");
  }
}
