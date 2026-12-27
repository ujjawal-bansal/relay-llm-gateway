package dev.relay.controller;

import dev.relay.config.Settings;
import dev.relay.service.AccessService;
import jakarta.servlet.http.*;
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
  void login(
      @RequestBody Map<String, String> body, HttpServletRequest req, HttpServletResponse res) {
    String token = auth.login(body.get("key"), req.getRemoteAddr());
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
