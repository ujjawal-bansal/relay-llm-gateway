package dev.relay;

import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/console")
class Console {
  private final Settings cfg;
  private final Store store;
  private final Providers providers;
  private final Limits limits;

  Console(Settings cfg, Store store, Providers providers, Limits limits) {
    this.cfg = cfg;
    this.store = store;
    this.providers = providers;
    this.limits = limits;
  }

  @GetMapping("/config")
  Object config(@RequestAttribute ConsoleAuth.Identity identity) {
    return Map.of(
        "role",
        identity.role(),
        "monthlySavings",
        store.monthlySavings(),
        "demo",
        cfg.demo,
        "fx",
        cfg.fx,
        "models",
        providers.routes(),
        "threshold",
        store.threshold(),
        "teams",
        cfg.teams.stream()
            .map(
                t ->
                    Map.of(
                        "name",
                        t.name(),
                        "budget",
                        t.budget(),
                        "rpm",
                        t.rpm(),
                        "spent",
                        limits.spent(t)))
            .toList(),
        "prompts",
        identity.role() == ConsoleAuth.Role.VIEWER ? List.of() : store.prompts(),
        "experiments",
        identity.role() == ConsoleAuth.Role.VIEWER ? List.of() : store.experiments());
  }

  record Draft(String name, String body) {}

  @PostMapping("/prompts")
  Prompt create(@RequestBody Draft p) {
    return store.create(p.name(), p.body());
  }

  @PostMapping("/experiments")
  void test(@RequestBody Experiment e) {
    if (e.control() < 1 || e.variant() < 1) throw new Failure(400, "Choose two versions");
    store.test(e);
  }

  @PostMapping("/threshold")
  void threshold(@RequestBody Map<String, Double> body) {
    store.threshold(body.getOrDefault("value", 0d));
  }

  @PostMapping("/rate")
  void rate(@RequestBody Rating r) {
    store.rate(r, "");
  }

  @GetMapping("/rating")
  Object rating(@RequestParam String id) {
    return Optional.ofNullable(store.rating(id)).orElse(0);
  }

  private long window(int hours) {
    if (!Set.of(1, 24, 168, 720).contains(hours)) throw new Failure(400, "Unsupported time window");
    return hours * 3600000L;
  }

  @GetMapping("/logs")
  List<Entry> logs(
      @RequestParam(defaultValue = "24") int hours,
      @RequestParam(defaultValue = "") String team,
      @RequestParam(defaultValue = "") String model,
      @RequestParam(defaultValue = "") String filter,
      @RequestParam(defaultValue = "0") int page,
      @RequestParam(defaultValue = "") Long before) {
    long end = before == null ? System.currentTimeMillis() + 1 : before;
    return store.logs(
        end - window(hours), end, team, model, filter, 26, Math.clamp(page, 0, 1000000) * 25);
  }

  static class Totals {
    public long count,
        cost,
        latency,
        saved,
        hits,
        errors,
        positive,
        negative,
        misses,
        wrong,
        reviewed;

    void add(Store.Metric m) {
      count++;
      cost += m.cost();
      latency += m.latency();
      saved += m.saved();
      if (m.status() >= 400) errors++;
      if (m.rating() != null) {
        if (m.rating() == 1) positive++;
        else negative++;
      }
      if (m.cache().equals("miss")) misses++;
      if (m.cache().equals("hit")) {
        hits++;
        if (m.rating() != null) {
          reviewed++;
          if (m.rating() == -1) wrong++;
        }
      }
    }
  }

  static class Point extends Totals {
    private final TreeMap<Long, Integer> histogram = new TreeMap<>();
    public long time, p50, p99;
    public Map<String, Integer> providers = new HashMap<>();

    void record(Store.Metric m, String provider) {
      add(m);
      providers.merge(provider, 1, Integer::sum);
      histogram.merge(m.latency(), 1, Integer::sum);
    }

    void percentiles() {
      long seen = 0;
      for (var item : histogram.entrySet()) {
        if (seen < count * .50) p50 = item.getKey();
        if (seen < count * .99) p99 = item.getKey();
        seen += item.getValue();
      }
    }
  }

  @GetMapping("/stats")
  Object stats(
      @RequestParam(defaultValue = "24") int hours, @RequestParam(defaultValue = "") String team) {
    long end = System.currentTimeMillis() + 1, span = window(hours), start = end - span;
    int n = hours == 720 ? 30 : hours == 168 ? 42 : hours == 1 ? 30 : 48;
    long interval = span / n;
    Point[] points = new Point[n], prior = new Point[n];
    for (int i = 0; i < n; i++) {
      points[i] = new Point();
      points[i].time = start + i * interval;
      prior[i] = new Point();
      prior[i].time = start - span + i * interval;
    }
    Map<String, String> provider = new HashMap<>();
    for (Model m : cfg.models) provider.put(m.id(), m.provider());
    Totals current = new Totals(), previous = new Totals();
    Map<String, Totals> models = new HashMap<>(),
        teams = new HashMap<>(),
        prompts = new HashMap<>();
    store.scan(
        start - span,
        team,
        m -> {
          if (m.time() >= end) return;
          if (m.time() < start) {
            previous.add(m);
            prior[(int) ((m.time() - start + span) / interval)].add(m);
            return;
          }
          current.add(m);
          points[(int) ((m.time() - start) / interval)].record(
              m, provider.getOrDefault(m.model(), "Other"));
          models.computeIfAbsent(m.model(), k -> new Totals()).add(m);
          teams.computeIfAbsent(m.team(), k -> new Totals()).add(m);
          if (!m.prompt().isEmpty())
            prompts.computeIfAbsent(m.prompt() + "@" + m.version(), k -> new Totals()).add(m);
        });
    for (Point point : points) point.percentiles();
    return Map.of(
        "points",
        points,
        "prior",
        prior,
        "current",
        current,
        "previous",
        previous,
        "models",
        models,
        "teams",
        teams,
        "prompts",
        prompts);
  }
}
