package dev.relay.controller;

import static dev.relay.config.Settings.JSON;

import dev.relay.model.Failure;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

@RestControllerAdvice
class ApiErrors {
  static void error(HttpServletResponse res, int code, String message) throws IOException {
    res.setStatus(code);
    res.setContentType("application/json;charset=UTF-8");
    res.getWriter().write(JSON.writeValueAsString(problem(code, message)));
  }

  static Object problem(int code, String message) {
    return Map.of("error", Map.of("message", message, "type", "gateway_error", "code", code));
  }

  @ExceptionHandler(Failure.class)
  void failure(Failure e, HttpServletResponse res) throws IOException {
    error(res, e.status, e.getMessage());
  }
}
