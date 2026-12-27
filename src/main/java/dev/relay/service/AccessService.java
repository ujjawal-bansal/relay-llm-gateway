package dev.relay.service;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.*;
import com.nimbusds.jwt.*;
import dev.relay.config.Settings;
import dev.relay.model.Failure;
import dev.relay.model.Team;
import dev.relay.repository.LimitRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import org.springframework.stereotype.Service;

@Service
public class AccessService {
  public enum Role {
    VIEWER,
    OPERATOR,
    ADMIN
  }

  public record Identity(String id, Role role, Instant expiry) {}

  private static final String ISSUER = "relay", AUDIENCE = "relay-console";
  public static final int TTL = 1800;
  private final Settings cfg;
  private final LimitRepository limits;
  private final byte[] signingKey;
  private final Map<Role, String> keys = new EnumMap<>(Role.class);

  AccessService(Settings cfg, LimitRepository limits) {
    this.cfg = cfg;
    this.limits = limits;
    signingKey = cfg.get("RELAY_JWT_SECRET", "").getBytes(StandardCharsets.UTF_8);
    if (cfg.demo) return;
    if (signingKey.length < 32)
      throw new IllegalStateException("Set RELAY_JWT_SECRET to at least 32 random bytes");
    var seen = new HashSet<String>();
    cfg.teams.forEach(t -> seen.add(t.key()));
    for (String name :
        List.of(
            "RELAY_JWT_SECRET",
            "METRICS_KEY",
            "RELAY_ADMIN_KEY",
            "RELAY_OPERATOR_KEY",
            "RELAY_VIEWER_KEY")) {
      String value = cfg.get(name, "");
      if (value.isEmpty()) continue;
      if (value.length() < 24 || !seen.add(value))
        throw new IllegalStateException("Provide distinct credentials of at least 24 characters");
    }
    for (Role role : Role.values()) {
      String value = cfg.get("RELAY_" + role.name() + "_KEY", "");
      if (!value.isBlank()) keys.put(role, value);
    }
  }

  public Team authenticateTeam(String header) {
    return cfg.teams.stream()
        .filter(t -> equal("Bearer " + t.key(), header))
        .findFirst()
        .orElse(null);
  }

  public boolean allowMetrics(String header) {
    String key = cfg.get("METRICS_KEY", "");
    return !key.isBlank() && equal("Bearer " + key, header);
  }

  private static boolean equal(String a, String b) {
    return b != null
        && MessageDigest.isEqual(
            a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
  }

  public String login(String credential, String ip) {
    if (cfg.demo) return null;
    if (limits.countLogin(ip) > 12)
      throw new Failure(429, "Too many login attempts. Try again in one minute");
    Role role =
        keys.entrySet().stream()
            .filter(e -> equal(e.getValue(), credential))
            .map(Map.Entry::getKey)
            .findFirst()
            .orElseThrow(() -> new Failure(401, "Invalid console key"));
    Instant now = Instant.now();
    String id = UUID.randomUUID().toString();
    var claims =
        new JWTClaimsSet.Builder()
            .issuer(ISSUER)
            .audience(AUDIENCE)
            .subject(role.name())
            .issueTime(Date.from(now))
            .expirationTime(Date.from(now.plusSeconds(TTL)))
            .jwtID(id)
            .build();
    var jwt =
        new SignedJWT(
            new JWSHeader.Builder(JWSAlgorithm.HS256).type(JOSEObjectType.JWT).build(), claims);
    try {
      jwt.sign(new MACSigner(signingKey));
    } catch (JOSEException e) {
      throw new Failure(503, "Authentication unavailable");
    }
    limits.registerSession(id, role.name(), TTL);
    return jwt.serialize();
  }

  public Identity authenticate(String token) {
    if (cfg.demo) return new Identity("demo", Role.ADMIN, Instant.MAX);
    Identity identity;
    try {
      var jwt = SignedJWT.parse(token);
      if (!JWSAlgorithm.HS256.equals(jwt.getHeader().getAlgorithm())
          || !JOSEObjectType.JWT.equals(jwt.getHeader().getType())
          || !jwt.verify(new MACVerifier(signingKey))) return null;
      var claims = jwt.getJWTClaimsSet();
      if (!ISSUER.equals(claims.getIssuer())
          || !List.of(AUDIENCE).equals(claims.getAudience())
          || claims.getJWTID() == null
          || claims.getIssueTime().toInstant().isAfter(Instant.now().plusSeconds(5))) return null;
      identity =
          new Identity(
              claims.getJWTID(),
              Role.valueOf(claims.getSubject()),
              claims.getExpirationTime().toInstant());
    } catch (Exception e) {
      return null;
    }
    return valid(identity) ? identity : null;
  }

  public boolean valid(Identity who) {
    return who != null
        && (cfg.demo
            || (keys.containsKey(who.role())
                && who.expiry().isAfter(Instant.now())
                && limits.activeSession(who.id(), who.role().name())));
  }

  public void logout(Identity who) {
    if (!cfg.demo) limits.logout(who.id());
  }

  public boolean allowed(Role role, String method, String path) {
    if (role == Role.ADMIN) return true;
    return switch (method + " " + path) {
      case "GET /console/config", "GET /console/stats", "POST /console/logout" -> true;
      case "GET /live",
          "GET /console/logs",
          "GET /console/rating",
          "POST /console/run",
          "POST /console/rate" ->
          role == Role.OPERATOR;
      default -> false;
    };
  }
}
