package dev.relay.controller;

import static dev.relay.config.Settings.JSON;

import dev.relay.model.Failure;
import dev.relay.model.Rating;
import dev.relay.model.Team;
import dev.relay.service.ChatService;
import dev.relay.service.RatingService;
import jakarta.servlet.http.*;
import java.io.IOException;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

@RestController
class GatewayController {
  private final ChatService chat;
  private final RatingService ratings;

  GatewayController(ChatService chat, RatingService ratings) {
    this.chat = chat;
    this.ratings = ratings;
  }

  @GetMapping("/v1/models")
  Object models() {
    return chat.models();
  }

  @PostMapping("/v1/ratings")
  void vote(@RequestBody Rating r, @RequestAttribute Team team) {
    ratings.rate(r, team.name());
  }

  @PostMapping({"/v1/chat/completions", "/console/run"})
  void handle(HttpServletRequest request, HttpServletResponse response) throws IOException {
    int length = request.getContentLength();
    if (length > 256000) throw new Failure(413, "Request too large");
    // The servlet input stream ends at the request boundary. Avoid reserving a
    // large scratch buffer for small requests, but still cap chunked bodies.
    byte[] bytes = request.getInputStream().readNBytes(length < 0 ? 256001 : length);
    if (bytes.length > 256000) throw new Failure(413, "Request too large");
    JsonNode body;
    try {
      body = JSON.readTree(bytes);
    } catch (Exception e) {
      throw new Failure(400, "Malformed JSON");
    }
    if (body == null || !body.isObject()) throw new Failure(400, "Expected a JSON object");
    Team team = (Team) request.getAttribute("team");
    if (team == null && !"/console/run".equals(request.getServletPath()))
      throw new Failure(401, "Invalid key");

    chat.complete(
        team,
        body,
        "true".equalsIgnoreCase(request.getHeader("X-Relay-Cache")),
        !"false".equalsIgnoreCase(request.getHeader("X-Relay-Fallback")),
        new ChatResponse(response));
  }
}
