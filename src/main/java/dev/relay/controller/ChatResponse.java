package dev.relay.controller;

import static dev.relay.config.Settings.JSON;

import dev.relay.model.ClientGone;
import dev.relay.model.Message;
import dev.relay.service.ChatOutput;
import jakarta.servlet.http.HttpServletResponse;
import java.io.*;
import java.util.*;

/** Per-request OpenAI JSON and SSE encoding. Flush every delta as soon as it arrives. */
final class ChatResponse implements ChatOutput {
  private final HttpServletResponse response;
  private PrintWriter writer;
  private String id, model, chunkPrefix;
  private long created;
  private boolean stream;

  ChatResponse(HttpServletResponse response) {
    this.response = response;
  }

  @Override
  public void begin(String id, long created, int version, boolean stream) {
    this.id = id;
    this.created = created;
    this.stream = stream;
    response.setCharacterEncoding("UTF-8");
    response.setHeader("X-Request-Id", id);
    response.setHeader("X-Relay-Prompt-Version", "" + version);
    response.setHeader("X-Accel-Buffering", "no");
    response.setContentType(stream ? "text/event-stream" : "application/json");

    try {
      writer = response.getWriter();
    } catch (IOException ex) {
      throw new UncheckedIOException(ex);
    }
  }

  @Override
  public void cache(String outcome) {
    response.setHeader("X-Relay-Cache", outcome);
  }

  @Override
  public void model(String id) {
    model = id;
    response.setHeader("X-Relay-Model", id);
  }

  @Override
  public void delta(String text, int estimatedTokens, double estimatedCost) {
    if (chunkPrefix == null) {
      // IDs and model names are restricted to a safe ASCII alphabet. JSON-encode content
      // independently.
      chunkPrefix =
          "{\"id\":\""
              + id
              + "\",\"object\":\"chat.completion.chunk\",\"created\":"
              + created
              + ",\"model\":\""
              + model
              + "\",\"choices\":[{\"index\":0,\"delta\":{\"content\":";
    }
    event(
        chunkPrefix
            + JSON.writeValueAsString(text)
            + "},\"finish_reason\":null}],\"relay\":{\"estimated_tokens\":"
            + estimatedTokens
            + ",\"estimated_cost_usd\":"
            + estimatedCost
            + "}}");
  }

  @Override
  public void finish(Result result, boolean includeUsage) {
    int input = result.input(), output = result.output();
    var billing =
        Map.of(
            "cost_usd",
            result.cost() / 1e9,
            "estimated",
            result.estimated(),
            "cache",
            result.cache());
    var tokens =
        Map.of("prompt_tokens", input, "completion_tokens", output, "total_tokens", input + output);
    if (stream) {
      // Leave every content delta individually flushed. The final metadata,
      // optional usage and terminator are ready together and share one flush.
      writeFrame(
          JSON.writeValueAsString(
              envelope(
                  List.of(
                      Map.of("index", 0, "delta", Map.of(), "finish_reason", result.finish())))));
      if (includeUsage) {
        var finalChunk = envelope(List.of());
        finalChunk.put("usage", tokens);
        finalChunk.put("relay", billing);
        writeFrame(JSON.writeValueAsString(finalChunk));
      }
      event("[DONE]");
    } else {
      var json =
          envelope(
              List.of(
                  Map.of(
                      "index",
                      0,
                      "message",
                      new Message("assistant", result.text()),
                      "finish_reason",
                      result.finish())));
      json.put("usage", tokens);
      json.put("relay", billing);
      writer.write(JSON.writeValueAsString(json));
      writer.flush();
    }
  }

  private Map<String, Object> envelope(List<?> choices) {
    return new LinkedHashMap<>(
        Map.of(
            "id",
            id,
            "object",
            stream ? "chat.completion.chunk" : "chat.completion",
            "created",
            created,
            "model",
            model,
            "choices",
            choices));
  }

  private void writeFrame(String payload) {
    writer.write("data: " + payload + "\n\n");
  }

  private void event(String payload) {
    writeFrame(payload);
    if (writer.checkError()) throw new ClientGone();
  }

  @Override
  public void error(int status, String reason) {
    if (!response.isCommitted()) {
      try {
        ApiErrors.error(response, status, reason);
      } catch (IOException ex) {
        throw new UncheckedIOException(ex);
      }
    } else if (stream) {
      writeFrame(JSON.writeValueAsString(ApiErrors.problem(status, reason)));
      writer.flush();
    }
  }

  @Override
  public void close() {
    writer.close();
  }
}
