package dev.relay;

import static dev.relay.Settings.JSON;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.server.*;
import org.springframework.web.socket.*;
import org.springframework.web.socket.config.annotation.*;
import org.springframework.web.socket.handler.*;
import org.springframework.web.socket.server.HandshakeInterceptor;

@Configuration
@EnableWebSocket
class LiveFeed extends TextWebSocketHandler implements WebSocketConfigurer {
  private final ConsoleAuth auth;

  LiveFeed(ConsoleAuth auth) {
    this.auth = auth;
  }

  private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();

  public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
    registry
        .addHandler(this, "/live")
        .addInterceptors(
            new HandshakeInterceptor() {
              public boolean beforeHandshake(
                  ServerHttpRequest request,
                  ServerHttpResponse response,
                  WebSocketHandler handler,
                  Map<String, Object> attributes) {
                if (request instanceof ServletServerHttpRequest servlet) {
                  Object user = servlet.getServletRequest().getAttribute("identity");
                  if (user == null) return false;
                  attributes.put("identity", user);
                }
                return true;
              }

              public void afterHandshake(
                  ServerHttpRequest request,
                  ServerHttpResponse response,
                  WebSocketHandler handler,
                  Exception failure) {}
            });
  }

  public void afterConnectionEstablished(WebSocketSession session) {
    sessions.put(session.getId(), new ConcurrentWebSocketSessionDecorator(session, 5000, 256000));
  }

  public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
    sessions.remove(session.getId());
  }

  void publish(Entry e) {
    if (sessions.isEmpty()) return;
    TextMessage message = new TextMessage(JSON.writeValueAsString(e));
    for (var session : sessions.values())
      Thread.startVirtualThread(
          () -> {
            try {
              if (!auth.valid((ConsoleAuth.Identity) session.getAttributes().get("identity"))) {
                session.close();
                return;
              }
              session.sendMessage(message);
            } catch (Exception ex) {
              sessions.remove(session.getId());
              try {
                session.close();
              } catch (IOException ignored) {
              }
            }
          });
  }
}
