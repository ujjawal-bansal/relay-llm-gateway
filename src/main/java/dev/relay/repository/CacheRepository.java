package dev.relay.repository;

import dev.relay.model.Match;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedDeque;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;

@Repository
public class CacheRepository {
  private final JdbcTemplate db;
  private volatile double threshold = .95;

  public CacheRepository(Database database) {
    db = database.jdbc();
  }

  private record Sample(String scope, double[] vector, Match answer, long time) {}

  private final Deque<Sample> samples = new ConcurrentLinkedDeque<>();

  public Match nearest(String scope, double[] vector) {
    Match best = null;
    if (db == null) {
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
          db.query(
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

    return best;
  }

  public void save(String scope, double[] vector, String answer, int in, int out) {
    if (db == null) {
      samples.addFirst(
          new Sample(scope, vector, new Match(answer, in, out, 1), System.currentTimeMillis()));
      if (samples.size() > 1500) samples.pollLast();
    } else {
      db.update(
          "INSERT INTO answers(scope,embedding,answer,input,output) VALUES (?,?::vector,?,?,?)",
          scope,
          Arrays.toString(vector),
          answer,
          in,
          out);
    }
  }

  @Scheduled(fixedDelay = 3600000)
  void expire() {
    if (db != null) db.update("DELETE FROM answers WHERE created<now()-interval '24 hours'");
  }

  public double threshold() {
    if (db == null) return threshold;
    return db.queryForObject(
        "SELECT coalesce(max(value),0.95) FROM options WHERE id='threshold'", Double.class);
  }

  public void threshold(double v) {
    if (db == null) threshold = v;
    else
      db.update(
          "INSERT INTO options VALUES('threshold',?) ON CONFLICT(id) DO UPDATE SET"
              + " value=excluded.value",
          v);
  }
}
