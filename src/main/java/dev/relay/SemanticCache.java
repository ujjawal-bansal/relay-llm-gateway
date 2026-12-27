package dev.relay;

import static dev.relay.Settings.JSON;

import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.regex.Pattern;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
class SemanticCache {
  record Lookup(String scope, double[] vector, Match match, boolean hit) {}

  private record Sample(String scope, double[] vector, Match answer, long time) {}

  private final Deque<Sample> samples = new ConcurrentLinkedDeque<>();
  private final Store store;
  private final Settings cfg;
  private final Providers providers;
  private static final System.Logger log = System.getLogger("cache");

  SemanticCache(Store store, Settings cfg, Providers providers) {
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
      Match best = null;
      if (store.db == null) {
        for (Sample s : samples)
          if (s.scope().equals(scope) && s.time() > System.currentTimeMillis() - 86400000L) {
            double dot = 0;
            for (int i = 0; i < vector.length; i++) dot += vector[i] * s.vector()[i];
            Match a = s.answer();
            if (best == null || dot > best.score())
              best = new Match(a.answer(), a.input(), a.output(), Math.min(1, dot + 1e-12));
          }
      } else {
        var rows =
            store.db.query(
                """
                SELECT answer,input,output,1-(embedding <=> ?::vector) AS similarity FROM answers
                WHERE scope=? AND created>now()-interval '24 hours'
                ORDER BY similarity DESC LIMIT 1
                """,
                (rs, i) -> new Match(rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getDouble(4)),
                Arrays.toString(vector),
                scope);
        if (!rows.isEmpty()) best = rows.getFirst();
      }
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
    if (store.db == null) {
      samples.addFirst(
          new Sample(
              lookup.scope(),
              lookup.vector(),
              new Match(answer, in, out, 1),
              System.currentTimeMillis()));
      if (samples.size() > 1500) samples.pollLast();
    } else
      try {
        store.db.update(
            "INSERT INTO answers(scope,embedding,answer,input,output) VALUES (?,?::vector,?,?,?)",
            lookup.scope(),
            Arrays.toString(lookup.vector()),
            answer,
            in,
            out);
      } catch (RuntimeException e) {
        log.log(System.Logger.Level.WARNING, "Cache insert failed");
      }
  }

  @Scheduled(fixedDelay = 3600000)
  void expire() {
    if (store.db != null)
      store.db.update("DELETE FROM answers WHERE created<now()-interval '24 hours'");
  }
}
