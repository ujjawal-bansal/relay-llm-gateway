package dev.relay.controller;

import dev.relay.config.Settings;
import dev.relay.model.Failure;
import dev.relay.service.AccessService;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.*;
import org.springframework.web.bind.annotation.*;

@RestController
class SessionController {
  private static final String COOKIE = "relay_session";
  private final AccessService auth;
  private final Settings cfg;

  SessionController(AccessService auth, Settings cfg) {
    this.auth = auth;
    this.cfg = cfg;
  }

  static String token(HttpServletRequest req) {
    return Arrays.stream(req.getCookies() == null ? new Cookie[0] : req.getCookies())
        .filter(c -> COOKIE.equals(c.getName()))
        .map(Cookie::getValue)
        .findFirst()
        .orElse("");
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

  @PostMapping("/console/login")
  void login(HttpServletRequest req, HttpServletResponse res) throws IOException {
    // Bound the only public JSON body even when sent with chunked transfer encoding.
    byte[] bytes = req.getInputStream().readNBytes(4097);
    if (bytes.length > 4096) throw new Failure(413, "Login request too large");
    String credential;
    try {
      credential = Settings.JSON.readTree(bytes).path("key").asString("");
    } catch (RuntimeException invalid) {
      throw new Failure(400, "Expected a JSON object");
    }
    String token = auth.login(credential, req.getRemoteAddr());
    if (token != null) res.addCookie(cookie(token, AccessService.TTL, req));
  }

  @PostMapping("/console/logout")
  void logout(
      @RequestAttribute AccessService.Identity identity,
      HttpServletRequest req,
      HttpServletResponse res) {
    auth.logout(identity);
    res.addCookie(cookie("", 0, req));
  }
}
