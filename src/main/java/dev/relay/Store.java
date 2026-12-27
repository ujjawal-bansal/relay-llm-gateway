package dev.relay;

import static dev.relay.Settings.JSON;

import com.zaxxer.hikari.*;
import jakarta.annotation.PreDestroy;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;

@Component
class Store {
  private final long retentionDays;
  private final HikariDataSource pool;
  final JdbcTemplate db;
  private final Deque<Entry> memory = new ConcurrentLinkedDeque<>();
  private final Map<String, Integer> ratings = new ConcurrentHashMap<>();
  private final List<Prompt> templates = new CopyOnWriteArrayList<>();
  private final Map<String, Experiment> splits = new ConcurrentHashMap<>();
  private volatile double threshold = .95;

  Store(Settings cfg) {
    retentionDays = Long.parseLong(cfg.get("RELAY_LOG_RETENTION_DAYS", "0"));
    if (retentionDays < 0 || retentionDays > 36500)
      throw new IllegalArgumentException("Invalid log retention");

    if (cfg.demo) {
      db = null;
      pool = null;
      return;
    }
    HikariConfig hc = new HikariConfig();
    hc.setJdbcUrl(cfg.get("DATABASE_URL", "jdbc:postgresql://localhost:5432/relay"));
    hc.setUsername(cfg.get("DB_USER", "relay"));
    hc.setPassword(cfg.get("DB_PASSWORD", ""));
    hc.addDataSourceProperty("reWriteBatchedInserts", "true");
    hc.setMaximumPoolSize(20);
    hc.setConnectionTimeout(4000);
    pool = new HikariDataSource(hc);
    new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(pool);
    db = new JdbcTemplate(pool);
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

  @PreDestroy
  void close() {
    if (pool != null) pool.close();
  }

  void save(Entry e) {
    if (db == null) {
      memory.addFirst(e);
      return;
    }
    saveBatch(List.of(e));
  }

  void saveBatch(Collection<Entry> entries) {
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

  List<Entry> logs(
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

  long monthlySavings() {
    long from =
        java.time.YearMonth.now(java.time.ZoneOffset.UTC)
            .atDay(1)
            .atStartOfDay(java.time.ZoneOffset.UTC)
            .toInstant()
            .toEpochMilli();
    if (db == null)
      return memory.stream().takeWhile(e -> e.time() >= from).mapToLong(Entry::saved).sum();
    return db.queryForObject(
        "SELECT coalesce(sum(saved),0) FROM requests WHERE ts>=?", Long.class, from);
  }

  Integer rating(String id) {
    if (db == null) return ratings.get(id);
    return db.queryForObject("SELECT max(rating) FROM requests WHERE id=?", Integer.class, id);
  }

  void rate(Rating r, String team) {
    if (r.value() != 1 && r.value() != -1) throw new Failure(400, "Invalid rating");
    if (db == null) {
      if (memory.stream()
          .anyMatch(e -> e.id().equals(r.id()) && (team.isEmpty() || e.team().equals(team)))) {
        ratings.put(r.id(), r.value());
        return;
      }
    } else if (db.update(
            "UPDATE requests SET rating=? WHERE id=? AND (?='' OR team=?)",
            r.value(),
            r.id(),
            team,
            team)
        > 0) return;
    throw new Failure(404, "Request not found or pending ingestion");
  }

  record Metric(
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

  void scan(long since, String team, Consumer<Metric> consume) {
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

  List<Prompt> prompts() {
    if (db == null) return List.copyOf(templates);
    return db.query(
        "SELECT * FROM prompts ORDER BY name,version",
        (r, i) -> new Prompt(r.getString(1), r.getInt(2), r.getString(3), r.getLong(4)));
  }

  synchronized Prompt create(String name, String text) {
    if (name == null
        || !name.matches("[a-zA-Z0-9_-]{1,48}")
        || text == null
        || text.isBlank()
        || text.length() > 8000)
      throw new Failure(400, "Use a short prompt name and 1–8000 characters of text");
    int version =
        prompts().stream()
                .filter(p -> p.name().equals(name))
                .mapToInt(Prompt::version)
                .max()
                .orElse(0)
            + 1;
    Prompt p = new Prompt(name, version, Privacy.scrub(text), System.currentTimeMillis());
    if (db == null) templates.add(p);
    else
      try {
        db.update("INSERT INTO prompts VALUES(?,?,?,?)", name, version, p.body(), p.created());
      } catch (org.springframework.dao.DuplicateKeyException e) {
        throw new Failure(409, "Version conflict. Retry save");
      }
    return p;
  }

  List<Experiment> experiments() {
    if (db == null) return List.copyOf(splits.values());
    return db.query(
        "SELECT * FROM experiments",
        (r, i) -> new Experiment(r.getString(1), r.getInt(2), r.getInt(3), r.getInt(4)));
  }

  void test(Experiment e) {
    if (e.percent() < 0 || e.percent() > 100 || e.control() == e.variant())
      throw new Failure(400, "Invalid split or identical versions");
    resolve(e.name(), e.control(), "");
    resolve(e.name(), e.variant(), "");
    if (db == null) splits.put(e.name(), e);
    else
      db.update(
          """
          INSERT INTO experiments VALUES(?,?,?,?) ON CONFLICT(name) DO UPDATE SET
          control=excluded.control,variant=excluded.variant,percent=excluded.percent
          """,
          e.name(),
          e.control(),
          e.variant(),
          e.percent());
  }

  Prompt resolve(String name, int version, String key) {
    if (name == null || name.isBlank() || version < 0) throw new Failure(400, "Invalid prompt");
    var experiment = experiments().stream().filter(e -> e.name().equals(name)).findFirst();
    int target = version;
    if (target == 0 && experiment.isPresent()) {
      var e = experiment.get();
      target =
          Math.floorMod(Objects.hash(name, key), 100) < e.percent() ? e.variant() : e.control();
    }
    int v = target;
    return prompts().stream()
        .filter(p -> p.name().equals(name) && (v == 0 || p.version() == v))
        .max(Comparator.comparingInt(Prompt::version))
        .orElseThrow(() -> new Failure(404, "Prompt version not found"));
  }

  double threshold() {
    if (db == null) return threshold;
    return db.queryForObject(
        "SELECT coalesce(max(value),0.95) FROM options WHERE id='threshold'", Double.class);
  }

  void threshold(double v) {
    if (!(v >= .8 && v <= 1)) throw new Failure(400, "Threshold must be 0.80–1.00");
    if (db == null) threshold = v;
    else
      db.update(
          "INSERT INTO options VALUES('threshold',?) ON CONFLICT(id) DO UPDATE SET"
              + " value=excluded.value",
          v);
  }
}
