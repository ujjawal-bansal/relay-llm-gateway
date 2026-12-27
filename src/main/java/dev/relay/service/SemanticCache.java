package dev.relay.service;

import static dev.relay.config.Settings.JSON;

import dev.relay.config.Settings;
import dev.relay.model.Failure;
import dev.relay.model.Match;
import dev.relay.model.Message;
import dev.relay.model.Model;
import dev.relay.model.Query;
import dev.relay.model.Team;
import dev.relay.repository.CacheRepository;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

@Service
public class SemanticCache {
  record Lookup(String scope, double[] vector, Match match, boolean hit) {}

  private final CacheRepository store;
  private final Settings cfg;
  private final Providers providers;
  private static final System.Logger log = System.getLogger("cache");

  SemanticCache(CacheRepository store, Settings cfg, Providers providers) {
    this.store = store;
    this.cfg = cfg;
    this.providers = providers;
  }

  private static final Pattern GUARD = guardPattern();

  private static Pattern guardPattern() {
    try {
      String pattern =
          new org.springframework.core.io.ClassPathResource("cache-guards.regex")
              .getContentAsString(StandardCharsets.UTF_8)
              .strip();
      return Pattern.compile(pattern, Pattern.UNICODE_CHARACTER_CLASS);
    } catch (java.io.IOException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  static List<String> guards(String text) {
    return GUARD
        .matcher(text.toLowerCase(Locale.ROOT))
        .results()
        .map(java.util.regex.MatchResult::group)
        .toList();
  }

  Lookup find(Team team, Model model, Query q) {
    return find(team, model, q, "");
  }

  Lookup find(Team team, Model model, Query q, String user) {
    try {
      List<Message> messages = q.messages();
      String embed = cfg.get("EMBED_MODEL", "nomic-embed-text");
      String context =
          JSON.writeValueAsString(
              List.of(
                  // Isolate pre-upgrade answers even if this prompt has no guard words.
                  "intent-v2",
                  team.name(),
                  user,
                  guards(messages.getLast().content()),
                  model.id(),
                  embed,
                  q.max(),
                  q.temperature(),
                  q.prompt(),
                  q.version(),
                  messages.subList(0, messages.size() - 1)));
      String scope =
          HexFormat.of()
              .formatHex(
                  MessageDigest.getInstance("SHA-256")
                      .digest(context.getBytes(StandardCharsets.UTF_8)));
      double[] vector = embed(messages.getLast().content(), embed);
      if (vector == null) return null;
      Match best = store.nearest(scope, vector);
      return new Lookup(scope, vector, best, best != null && best.score() >= store.threshold());
    } catch (Exception e) {
      log.log(System.Logger.Level.WARNING, "Cache lookup bypassed");
      return null;
    }
  }

  private double[] embed(String text, String name) throws Exception {
    if (cfg.demo) {
      double[] v = new double[2048];
      for (String word : text.toLowerCase(Locale.ROOT).split("\\s+"))
        v[Math.floorMod(word.hashCode(), v.length)]++;
      double norm = Math.sqrt(Arrays.stream(v).map(x -> x * x).sum());
      return Arrays.stream(v).map(x -> x / norm).toArray();
    }
    String url = cfg.get("EMBED_URL", cfg.url("Ollama"));
    if (url.isEmpty()) return null;
    var req =
        HttpRequest.newBuilder(URI.create(url + "/api/embed"))
            .timeout(Duration.ofSeconds(4))
            .header("Content-Type", "application/json")
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    JSON.writeValueAsString(
                        Map.of("model", name, "input", text, "truncate", false))))
            .build();
    var res = providers.http.send(req, HttpResponse.BodyHandlers.ofString());
    if (res.statusCode() != 200) return null;
    return JSON.treeToValue(JSON.readTree(res.body()).path("embeddings").path(0), double[].class);
  }

  void save(Lookup lookup, String answer, int in, int out) {
    if (lookup == null || answer.isBlank() || !answer.equals(Privacy.scrub(answer))) return;

    try {
      store.save(lookup.scope(), lookup.vector(), answer, in, out);
    } catch (RuntimeException e) {
      log.log(System.Logger.Level.WARNING, "Cache insert failed");
    }
  }

  double threshold() {
    return store.threshold();
  }

  void threshold(double v) {
    if (!(v >= .8 && v <= 1)) throw new Failure(400, "Threshold must be 0.80–1.00");
    store.threshold(v);
  }
}
