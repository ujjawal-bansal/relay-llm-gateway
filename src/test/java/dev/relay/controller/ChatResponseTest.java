package dev.relay.controller;

import static dev.relay.config.Settings.JSON;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

class ChatResponseTest {
  @Test
  void failureBeforeStreamingUsesAnHttpError() throws Exception {
    var http = new MockHttpServletResponse();
    var output = new ChatResponse(http);
    output.begin("id", 1, 3, true);
    output.error(429, "Rate limit exceeded");
    assertEquals(429, http.getStatus());
    assertTrue(http.getContentType().startsWith("application/json"));
    assertEquals(429, JSON.readTree(http.getContentAsString()).path("error").path("code").asInt());
  }

  @Test
  void failureAfterFirstTokenEndsWithAnErrorFrameWithoutDone() throws Exception {
    var http = new MockHttpServletResponse();
    var output = new ChatResponse(http);
    output.begin("id", 1, 3, true);
    output.model("llama3.2");
    output.delta("one", 5, 0);
    assertTrue(http.isCommitted());
    assertEquals("3", http.getHeader("X-Relay-Prompt-Version"));
    assertEquals("llama3.2", http.getHeader("X-Relay-Model"));
    output.error(502, "Provider stream interrupted");
    List<String> events =
        http.getContentAsString().lines().filter(line -> !line.isBlank()).toList();
    assertEquals(2, events.size());
    assertTrue(events.stream().allMatch(line -> line.startsWith("data: ")));
    var first = JSON.readTree(events.getFirst().substring(6));
    assertEquals("one", first.at("/choices/0/delta/content").asString());
    assertEquals(502, JSON.readTree(events.getLast().substring(6)).at("/error/code").asInt());
  }
}
