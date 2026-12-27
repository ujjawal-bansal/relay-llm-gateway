package dev.relay;

import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.*;
import com.nimbusds.jwt.*;
import jakarta.servlet.http.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
class ConsoleAuth {
  enum Role {
    VIEWER,
    OPERATOR,
    ADMIN
  }

  record Identity(String id, Role role, Instant expiry) {}

  static final String COOKIE = "relay_session";
  private static final String ISSUER = "relay", AUDIENCE = "relay-console";
  private static final int TTL = 1800;
  private final Settings cfg;
  private final Limits limits;
  private final byte[] signingKey;
  private final Map<Role, String> keys = new EnumMap<>(Role.class);

  ConsoleAuth(Settings cfg, Limits limits) {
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

  static boolean equal(String a, String b) {
    return b != null
        && MessageDigest.isEqual(
            a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
  }

  private Cookie cookie(String value, int seconds, HttpServletRequest req) {
    var cookie = new Cookie(COOKIE, value);
    cookie.setHttpOnly(true);
    cookie.setSecure(
        req.isSecure() || Boolean.parseBoolean(cfg.get("RELAY_SECURE_COOKIES", "false")));
    cookie.setAttribute("SameSite", "Strict");
    cookie.setMaxAge(seconds);
    cookie.setPath("/");
    return cookie;
  }

  void login(String credential, HttpServletRequest req, HttpServletResponse res) {
    if (cfg.demo) return;
    limits.loginAttempt(req.getRemoteAddr());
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
    res.addCookie(cookie(jwt.serialize(), TTL, req));
  }

  Identity authenticate(HttpServletRequest req) {
    if (cfg.demo) return new Identity("demo", Role.ADMIN, Instant.MAX);
    String token =
        Arrays.stream(req.getCookies() == null ? new Cookie[0] : req.getCookies())
            .filter(c -> COOKIE.equals(c.getName()))
            .map(Cookie::getValue)
            .findFirst()
            .orElse("");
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

  boolean valid(Identity who) {
    return who != null
        && (cfg.demo
            || (keys.containsKey(who.role())
                && who.expiry().isAfter(Instant.now())
                && limits.activeSession(who.id(), who.role().name())));
  }

  void logout(Identity who, HttpServletRequest req, HttpServletResponse res) {
    if (!cfg.demo) limits.logout(who.id());
    res.addCookie(cookie("", 0, req));
  }

  boolean allowed(Role role, String method, String path) {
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
