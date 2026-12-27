package dev.relay.repository;

import dev.relay.model.Experiment;
import dev.relay.model.Prompt;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class PromptRepository {
  private final JdbcTemplate db;
  private final List<Prompt> templates = new CopyOnWriteArrayList<>();
  private final Map<String, Experiment> splits = new ConcurrentHashMap<>();

  public PromptRepository(Database database) {
    db = database.jdbc();
  }

  public List<Prompt> prompts() {
    if (db == null) return List.copyOf(templates);
    return db.query(
        "SELECT * FROM prompts ORDER BY name,version",
        (r, i) -> new Prompt(r.getString(1), r.getInt(2), r.getString(3), r.getLong(4)));
  }

  public void insert(Prompt p) {
    if (db == null) templates.add(p);
    else
      db.update(
          "INSERT INTO prompts VALUES(?,?,?,?)", p.name(), p.version(), p.body(), p.created());
  }

  public List<Experiment> experiments() {
    if (db == null) return List.copyOf(splits.values());
    return db.query(
        "SELECT * FROM experiments",
        (r, i) -> new Experiment(r.getString(1), r.getInt(2), r.getInt(3), r.getInt(4)));
  }

  public void saveExperiment(Experiment e) {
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
}
