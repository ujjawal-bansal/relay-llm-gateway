package dev.relay.repository;

import dev.relay.config.Settings;
import dev.relay.model.Failure;
import dev.relay.model.Team;
import jakarta.annotation.PreDestroy;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Repository;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.exceptions.JedisNoScriptException;

@Repository
public class LimitRepository {
  private static final String RATE_STEP =
      """
      local now = redis.call('TIME')
      local ms = now[1]*1000 + math.floor(now[2]/1000)
      local rpm = tonumber(ARGV[1])
      local state = redis.call('HMGET',KEYS[1],'tokens','last')
      local tokens = math.min(rpm,(tonumber(state[1]) or rpm)
                + math.max(0,ms-(tonumber(state[2]) or ms))*rpm/60000)
      if tokens < 1 then return 0 end
      redis.call('HSET',KEYS[1],'tokens',tokens-1,'last',ms)
      redis.call('EXPIRE',KEYS[1],120)
      """;
  private static final String TAKE = RATE_STEP + "return 1";
  private static final String RESERVE =
      """
      local spent = tonumber(redis.call('GET',KEYS[1]) or '0')
      if spent + tonumber(ARGV[1]) > tonumber(ARGV[2]) then return 0 end
      redis.call('INCRBY',KEYS[1],ARGV[1])
      redis.call('EXPIRE',KEYS[1],3456000)
      return 1
      """;

  // The common non-cached path consumes one rate token and reserves the charge
  // in one server-side transaction. A rejected budget still consumes the token.
  private static final String ADMIT =
      RATE_STEP
          + """
          local spent = tonumber(redis.call('GET',KEYS[2]) or '0')
          if spent + tonumber(ARGV[2]) > tonumber(ARGV[3]) then return -1 end
          redis.call('INCRBY',KEYS[2],ARGV[2])
          redis.call('EXPIRE',KEYS[2],3456000)
          return 1
          """;

  public long admit(Team t, String key, long amount, long cap) {
    if (redis == null) {
      if (!take(t)) return 0;
      return reserve(key, amount, cap) ? 1 : -1;
    }
    return (Long)
        execute(
            ADMIT,
            List.of("relay:rate:" + t.name(), key),
            List.of("" + t.rpm(), "" + amount, "" + cap));
  }

  private final JedisPooled redis;
  private final Map<String, String> scriptIds = new HashMap<>();
  private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();
  private final Map<String, Long> ledger = new HashMap<>();

  private record Session(String role, Instant expiry) {}

  private record Attempts(long count, Instant expiry) {}

  private final Map<String, Session> sessions = new HashMap<>();
  private final Map<String, Attempts> logins = new HashMap<>();

  public LimitRepository(Settings cfg) {
    var pool =
        new org.apache.commons.pool2.impl.GenericObjectPoolConfig<redis.clients.jedis.Connection>();
    pool.setMaxTotal(16);
    pool.setMaxIdle(16);
    pool.setMaxWait(Duration.ofSeconds(2));
    redis =
        cfg.inMemory()
            ? null
            : new JedisPooled(
                pool, java.net.URI.create(cfg.get("REDIS_URL", "redis://localhost:6379")));
    if (redis != null) {
      try {
        for (String script : List.of(TAKE, RESERVE, ADMIT)) {
          scriptIds.put(script, redis.scriptLoad(script));
        }
      } catch (RuntimeException failure) {
        redis.close();
        throw failure;
      }
    }
  }

  private Object execute(String script, List<String> keys, List<String> args) {
    try {
      return redis.evalsha(scriptIds.get(script), keys, args);
    } catch (JedisNoScriptException missing) {
      // NOSCRIPT guarantees the operation did not execute. EVAL repopulates the
      // same script ID after a restart. Never repeat a mutation on a timeout.
      return redis.eval(script, keys, args);
    }
  }

  public long countLogin(String ip) {
    if (redis == null) {
      synchronized (logins) {
        var now = Instant.now();
        var entry = logins.get(ip);
        if (entry == null || !entry.expiry().isAfter(now)) {
          if (logins.size() >= 2048) {
            logins.values().removeIf(v -> !v.expiry().isAfter(now));
            if (logins.size() >= 2048) return Long.MAX_VALUE;
          }
          entry = new Attempts(0, now.plusSeconds(60));
        }
        var next = new Attempts(entry.count() + 1, entry.expiry());
        logins.put(ip, next);
        return next.count();
      }
    }
    String script =
        """
        local count=redis.call('INCR',KEYS[1])
        if count==1 then redis.call('EXPIRE',KEYS[1],60) end
        return count
        """;
    return (Long) redis.eval(script, List.of("relay:login:" + ip), List.of());
  }

  public void registerSession(String id, String role, int ttl) {
    if (redis == null) {
      synchronized (sessions) {
        var now = Instant.now();
        sessions.values().removeIf(s -> !s.expiry().isAfter(now));
        if (sessions.size() >= 512) throw new Failure(429, "Too many sessions");
        sessions.put(id, new Session(role, now.plusSeconds(ttl)));
      }
      return;
    }
    redis.setex("relay:session:" + id, ttl, role);
  }

  public boolean activeSession(String id, String role) {
    if (redis == null) {
      synchronized (sessions) {
        var session = sessions.get(id);
        return session != null
            && session.role().equals(role)
            && session.expiry().isAfter(Instant.now());
      }
    }
    return role.equals(redis.get("relay:session:" + id));
  }

  public void logout(String id) {
    if (redis == null) {
      synchronized (sessions) {
        sessions.remove(id);
      }
      return;
    }
    redis.del("relay:session:" + id);
  }

  @PreDestroy
  public void close() {
    if (redis != null) redis.close();
  }

  private static class Bucket {
    double tokens;
    long time;
  }

  public boolean take(Team team) {
    boolean ok;
    if (redis != null) {
      ok =
          Long.valueOf(1)
              .equals(
                  execute(TAKE, List.of("relay:rate:" + team.name()), List.of("" + team.rpm())));
    } else {
      Bucket b = buckets.computeIfAbsent(team.name(), k -> new Bucket());
      synchronized (b) {
        long now = System.currentTimeMillis();
        b.tokens = Math.min(team.rpm(), b.tokens + (now - b.time) * team.rpm() / 60000d);
        b.time = now;
        ok = b.tokens >= 1;
        if (ok) b.tokens--;
      }
    }
    return ok;
  }

  public long spent(String key) {
    if (redis == null)
      synchronized (ledger) {
        return ledger.getOrDefault(key, 0L);
      }
    String value = redis.get(key);
    return value == null ? 0L : Long.parseLong(value);
  }

  public void increment(String key, long cost) {
    if (redis != null) redis.incrBy(key, cost);
    else
      synchronized (ledger) {
        ledger.merge(key, cost, Long::sum);
      }
  }

  public boolean reserve(String key, long amount, long cap) {
    boolean ok;
    if (redis != null) {
      ok = Long.valueOf(1).equals(execute(RESERVE, List.of(key), List.of("" + amount, "" + cap)));
    } else
      synchronized (ledger) {
        ok = ledger.getOrDefault(key, 0L) + amount <= cap;
        if (ok) ledger.merge(key, amount, Long::sum);
      }
    return ok;
  }
}
