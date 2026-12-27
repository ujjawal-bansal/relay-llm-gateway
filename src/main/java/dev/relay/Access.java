package dev.relay;

import static dev.relay.Settings.JSON;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.util.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.filter.OncePerRequestFilter;

@RestController
class Access extends OncePerRequestFilter {
  private final Settings cfg;

  private final ConsoleAuth auth;

  Access(Settings cfg, ConsoleAuth auth) {
    this.cfg = cfg;
    this.auth = auth;
  }

  @PostMapping("/console/login")
  void login(
      @RequestBody Map<String, String> body, HttpServletRequest req, HttpServletResponse res) {
    auth.login(body.get("key"), req, res);
  }

  @PostMapping("/console/logout")
  void logout(
      @RequestAttribute ConsoleAuth.Identity identity,
      HttpServletRequest req,
      HttpServletResponse res) {
    auth.logout(identity, req, res);
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest req, HttpServletResponse res, FilterChain chain)
      throws IOException, ServletException {
    String path = req.getServletPath();
    res.setHeader("X-Content-Type-Options", "nosniff");
    res.setHeader("X-Frame-Options", "DENY");
    res.setHeader("Referrer-Policy", "no-referrer");
    res.setHeader(
        "Content-Security-Policy",
        "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self'"
            + " data:; connect-src 'self'; frame-ancestors 'none'; object-src 'none'; base-uri"
            + " 'none'");
    if (path.equals("/metrics")) {
      String key = cfg.get("METRICS_KEY", "");
      if (key.isBlank() || !ConsoleAuth.equal("Bearer " + key, req.getHeader("Authorization"))) {
        error(res, 401, "Metrics credential required");
        return;
      }
    }
    if (path.startsWith("/console") || path.startsWith("/live") || path.startsWith("/v1")) {
      res.setHeader("Cache-Control", "no-store");
      if (req.getContentLengthLong() > 256000) {
        error(res, 413, "Request too large");
        return;
      }
      if (path.startsWith("/v1/")) {
        String header = req.getHeader("Authorization");
        Team team =
            cfg.teams.stream()
                .filter(t -> ConsoleAuth.equal("Bearer " + t.key(), header))
                .findFirst()
                .orElse(null);
        if (team == null) {
          error(res, 401, "Invalid team key");
          return;
        }
        req.setAttribute("team", team);
        res.setHeader("X-Relay-Mode", cfg.demo ? "demo" : "live");
      } else {
        if (!req.getMethod().equals("GET") && !"1".equals(req.getHeader("X-Relay-Console"))) {
          error(res, 403, "Missing console header");
          return;
        }
        if (!path.equals("/console/login")) {
          ConsoleAuth.Identity identity;
          try {
            identity = auth.authenticate(req);
          } catch (RuntimeException e) {
            error(res, 503, "Authentication unavailable");
            return;
          }
          if (identity == null) {
            error(res, 401, "Sign in required");
            return;
          }
          if (!auth.allowed(identity.role(), req.getMethod(), path)) {
            error(res, 403, "Insufficient permissions");
            return;
          }
          req.setAttribute("identity", identity);
        }
      }
    }
    chain.doFilter(req, res);
  }

  static void error(HttpServletResponse res, int code, String message) throws IOException {
    res.setStatus(code);
    res.setContentType("application/json;charset=UTF-8");
    res.getWriter().write(JSON.writeValueAsString(problem(code, message)));
  }

  static Object problem(int code, String message) {
    return Map.of("error", Map.of("message", message, "type", "gateway_error", "code", code));
  }
}

@RestControllerAdvice
class Errors {
  @ExceptionHandler(Failure.class)
  void failure(Failure e, HttpServletResponse res) throws IOException {
    Access.error(res, e.status, e.getMessage());
  }
}
