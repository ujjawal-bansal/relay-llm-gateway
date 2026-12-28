package dev.relay.repository;

import com.zaxxer.hikari.*;
import dev.relay.config.Settings;
import jakarta.annotation.PreDestroy;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.stereotype.Component;

@Component
public class Database {
  private final HikariDataSource pool;
  private final JdbcTemplate db;

  public Database(Settings cfg) {
    if (cfg.inMemory()) {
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

  public JdbcTemplate jdbc() {
    return db;
  }

  @PreDestroy
  void close() {
    if (pool != null) pool.close();
  }
}
