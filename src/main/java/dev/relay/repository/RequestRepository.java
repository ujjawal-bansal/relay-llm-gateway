package dev.relay.repository;

import static dev.relay.config.Settings.JSON;

import dev.relay.config.Settings;
import dev.relay.model.Entry;
import dev.relay.model.Rating;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import org.springframework.jdbc.core.*;
import org.springframework.stereotype.Repository;

@Repository
public class RequestRepository {
  private final long retentionDays;
  private final JdbcTemplate db;
  private final Deque<Entry> memory = new ConcurrentLinkedDeque<>();
  private final Map<String, Integer> ratings = new ConcurrentHashMap<>();
  private final boolean standalone;
  private int retainedChars;

  private static int sizeOf(Entry e) {
    return e.response().length()
        + e.query().messages().stream().mapToInt(m -> m.content().length()).sum();
  }

  public RequestRepository(Settings cfg, Database database) {
    standalone = cfg.standalone;
    db = database.jdbc();
    retentionDays = Long.parseLong(cfg.get("RELAY_LOG_RETENTION_DAYS", "0"));
    if (retentionDays < 0 || retentionDays > 36500)
      throw new IllegalArgumentException("Invalid log retention");
  }

  @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 3600000, initialDelay = 60000)
  void expireRequests() {
    if (db == null || retentionDays == 0) return;
    long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(retentionDays);
    // Bound each transaction to keep lock times short.
    int removed;
    do {
      removed =
          db.update(
              "DELETE FROM requests WHERE id IN (SELECT id FROM requests WHERE ts<? ORDER BY ts"
                  + " LIMIT 1000)",
              cutoff);
    } while (removed == 1000);
  }

  public void save(Entry e) {
    if (standalone) {
      synchronized (memory) {
        memory.addFirst(e);
        retainedChars += sizeOf(e);
        while (memory.size() > 500 || retainedChars > 4_000_000) {
          var removed = memory.removeLast();
          retainedChars -= sizeOf(removed);
          ratings.remove(removed.id());
        }
      }
      return;
    }
    if (db == null) {
      memory.addFirst(e);
      return;
    }
    saveBatch(List.of(e));
  }

  public void saveBatch(Collection<Entry> entries) {
    db.batchUpdate(
        """
        INSERT INTO requests(id,ts,team,model,status,latency,cost,saved,cache,score,prompt,version,payload)
        VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb) ON CONFLICT DO NOTHING
        """,
        entries,
        100,
        (ps, e) -> {
          ps.setString(1, e.id());
          ps.setLong(2, e.time());
          ps.setString(3, e.team());
          ps.setString(4, e.model());
          ps.setInt(5, e.status());
          ps.setLong(6, e.latency());
          ps.setLong(7, e.cost());
          ps.setLong(8, e.saved());
          ps.setString(9, e.cache());
          ps.setDouble(10, e.score());
          ps.setString(11, e.query().prompt());
          ps.setInt(12, e.query().version());
          ps.setString(13, JSON.writeValueAsString(e));
        });
  }

  public List<Entry> logs(
      long since, long before, String team, String model, String filter, int size, int offset) {
    if (db == null) {
      return memory.stream()
          .filter(
              e ->
                  e.time() >= since
                      && e.time() < before
                      && (team.isBlank() || team.equals(e.team()))
                      && (model.isBlank() || model.equals(e.model()))
                      && switch (filter) {
                        case "errors" -> e.status() >= 400;
                        case "cached" -> e.cache().equals("hit");
                        case "success" -> e.status() == 200;
                        default -> true;
                      })
          .skip(offset)
          .limit(size)
          .toList();
    }
    String sql =
        "SELECT payload FROM requests WHERE ts>=? AND ts<? AND (?='' OR team=?) AND (?='' OR"
            + " model=?)";
    sql +=
        switch (filter) {
          case "errors" -> " AND status>=400";
          case "cached" -> " AND cache='hit'";
          case "success" -> " AND status=200";
          default -> "";
        };
    return db.query(
        sql + " ORDER BY ts DESC,id LIMIT ? OFFSET ?",
        (rs, i) -> JSON.readValue(rs.getString(1), Entry.class),
        since,
        before,
        team,
        team,
        model,
        model,
        size,
        offset);
  }

  public long savingsSince(long from) {
    if (db == null)
      return memory.stream().takeWhile(e -> e.time() >= from).mapToLong(Entry::saved).sum();
    return db.queryForObject(
        "SELECT coalesce(sum(saved),0) FROM requests WHERE ts>=?", Long.class, from);
  }

  public Integer rating(String id) {
    if (db == null) return ratings.get(id);
    return db.queryForObject("SELECT max(rating) FROM requests WHERE id=?", Integer.class, id);
  }

  public boolean rate(Rating r, String team) {
    if (db == null) {
      synchronized (memory) {
        if (memory.stream()
            .anyMatch(e -> e.id().equals(r.id()) && (team.isEmpty() || e.team().equals(team)))) {
          ratings.put(r.id(), r.value());
          return true;
        }
      }
    } else if (db.update(
            "UPDATE requests SET rating=? WHERE id=? AND (?='' OR team=?)",
            r.value(),
            r.id(),
            team,
            team)
        > 0) return true;
    return false;
  }

  public record Metric(
      long time,
      String model,
      String team,
      int status,
      long latency,
      long cost,
      long saved,
      String cache,
      double score,
      String prompt,
      int version,
      Integer rating) {}

  public void scan(long since, String team, Consumer<Metric> consume) {
    if (db == null) {
      for (Entry e : memory) {
        if (e.time() < since) break;
        if (team.isEmpty() || team.equals(e.team()))
          consume.accept(
              new Metric(
                  e.time(),
                  e.model(),
                  e.team(),
                  e.status(),
                  e.latency(),
                  e.cost(),
                  e.saved(),
                  e.cache(),
                  e.score(),
                  e.query().prompt(),
                  e.query().version(),
                  ratings.get(e.id())));
      }
      return;
    }
    // Use a server-side cursor so large windows don't buffer prompt bodies or all rows.
    db.execute(
        (ConnectionCallback<Void>)
            conn -> {
              conn.setAutoCommit(false);
              try (var stmt =
                  conn.prepareStatement(
                      """
                      SELECT ts,model,team,status,latency,cost,saved,cache,score,prompt,version,rating
                      FROM requests WHERE ts>=? AND (?='' OR team=?)
                      """)) {
                stmt.setFetchSize(2000);
                stmt.setLong(1, since);
                stmt.setString(2, team);
                stmt.setString(3, team);
                try (var rs = stmt.executeQuery()) {
                  while (rs.next())
                    consume.accept(
                        new Metric(
                            rs.getLong(1),
                            rs.getString(2),
                            rs.getString(3),
                            rs.getInt(4),
                            rs.getLong(5),
                            rs.getLong(6),
                            rs.getLong(7),
                            rs.getString(8),
                            rs.getDouble(9),
                            rs.getString(10),
                            rs.getInt(11),
                            rs.getObject(12, Integer.class)));
                }
              } finally {
                conn.rollback();
                conn.setAutoCommit(true);
              }
              return null;
            });
  }
}
