package dev.relay;

import jakarta.annotation.PreDestroy;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.exceptions.JedisNoScriptException;

@Component
class Limits {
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

  Hold admit(Team t, long amount) {
    if (redis == null) {
      check(t);
      return reserve(t, amount);
    }
    String key = key(t);
    long cap = Math.round(t.budget() * 1e9);
    long result =
        (Long)
            execute(
                ADMIT,
                List.of("relay:rate:" + t.name(), key),
                List.of("" + t.rpm(), "" + amount, "" + cap));
    if (result == 0) throw new Failure(429, "Rate limit exceeded");
    if (result < 0) throw new Failure(402, "Monthly budget exceeded");
    return new Hold(key, amount);
  }

  private final JedisPooled redis;
  private final Map<String, String> scriptIds = new HashMap<>();
  private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();
  private final Map<String, Long> ledger = new HashMap<>();

  Limits(Settings cfg) {
    var pool =
        new org.apache.commons.pool2.impl.GenericObjectPoolConfig<redis.clients.jedis.Connection>();
    pool.setMaxTotal(16);
    pool.setMaxIdle(16);
    pool.setMaxWait(Duration.ofSeconds(2));
    redis =
        cfg.demo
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

  void loginAttempt(String ip) {
    String script =
        """
        local count=redis.call('INCR',KEYS[1])
        if count==1 then redis.call('EXPIRE',KEYS[1],60) end
        return count
        """;
    if ((Long) redis.eval(script, List.of("relay:login:" + ip), List.of()) > 12)
      throw new Failure(429, "Too many login attempts. Try again in one minute");
  }

  void registerSession(String id, String role, int ttl) {
    redis.setex("relay:session:" + id, ttl, role);
  }

  boolean activeSession(String id, String role) {
    return role.equals(redis.get("relay:session:" + id));
  }

  void logout(String id) {
    redis.del("relay:session:" + id);
  }

  @PreDestroy
  void close() {
    if (redis != null) redis.close();
  }

  private static class Bucket {
    double tokens;
    long time;
  }

  void check(Team team) {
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
    if (!ok) throw new Failure(429, "Rate limit exceeded");
  }

  private String key(Team team) {
    return "relay:usage:" + YearMonth.now(ZoneOffset.UTC) + ":" + team.name();
  }

  long spent(Team team) {
    if (redis == null)
      synchronized (ledger) {
        return ledger.getOrDefault(key(team), 0L);
      }
    String value = redis.get(key(team));
    return value == null ? 0L : Long.parseLong(value);
  }

  void seed(Team team, long cost) {
    synchronized (ledger) {
      ledger.merge(key(team), cost, Long::sum);
    }
  }

  record Hold(String key, long amount) {}

  Hold reserve(Team team, long amount) {
    long cap = Math.round(team.budget() * 1e9);
    String key = key(team);
    boolean ok;
    if (redis != null) {
      ok = Long.valueOf(1).equals(execute(RESERVE, List.of(key), List.of("" + amount, "" + cap)));
    } else
      synchronized (ledger) {
        ok = ledger.getOrDefault(key, 0L) + amount <= cap;
        if (ok) ledger.merge(key, amount, Long::sum);
      }
    if (!ok) throw new Failure(402, "Monthly budget exceeded");
    return new Hold(key, amount);
  }

  // Use the original month even if a call spans midnight on the first.
  void settle(Hold hold, long cost) {
    long delta = cost - hold.amount();
    if (delta == 0) return;
    if (redis != null) redis.incrBy(hold.key(), delta);
    else
      synchronized (ledger) {
        ledger.merge(hold.key(), delta, Long::sum);
      }
  }
}
