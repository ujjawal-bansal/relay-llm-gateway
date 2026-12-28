package dev.relay.controller;

import dev.relay.config.Settings;
import dev.relay.model.Team;
import dev.relay.service.AccessService;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
class AccessFilter extends OncePerRequestFilter {
  private final Settings cfg;
  private final AccessService auth;

  AccessFilter(Settings cfg, AccessService auth) {
    this.cfg = cfg;
    this.auth = auth;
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
      if (!auth.allowMetrics(req.getHeader("Authorization"))) {
        ApiErrors.error(res, 401, "Metrics credential required");
        return;
      }
    }
    if (path.startsWith("/console") || path.startsWith("/live") || path.startsWith("/v1")) {
      res.setHeader("Cache-Control", "no-store");
      if (req.getContentLengthLong() > 256000) {
        ApiErrors.error(res, 413, "Request too large");
        return;
      }
      if (path.startsWith("/v1/")) {
        Team team = auth.authenticateTeam(req.getHeader("Authorization"));
        if (team == null) {
          ApiErrors.error(res, 401, "Invalid team key");
          return;
        }
        req.setAttribute("team", team);
        res.setHeader("X-Relay-Mode", cfg.demo ? "demo" : cfg.standalone ? "standalone" : "live");
      } else {
        if (!req.getMethod().equals("GET") && !"1".equals(req.getHeader("X-Relay-Console"))) {
          ApiErrors.error(res, 403, "Missing console header");
          return;
        }
        if (!path.equals("/console/login")) {
          AccessService.Identity identity;
          try {
            identity = auth.authenticate(SessionController.token(req));
          } catch (RuntimeException e) {
            ApiErrors.error(res, 503, "Authentication unavailable");
            return;
          }
          if (identity == null) {
            if (cfg.standalone && Boolean.parseBoolean(cfg.get("RELAY_SHOW_PUBLIC_DEMO", "false")))
              res.setHeader("X-Relay-Public-Demo", "1");
            ApiErrors.error(res, 401, "Sign in required");
            return;
          }
          if (!auth.allowed(identity.role(), req.getMethod(), path)) {
            ApiErrors.error(res, 403, "Insufficient permissions");
            return;
          }
          req.setAttribute("identity", identity);
        }
      }
    }
    chain.doFilter(req, res);
  }
}
