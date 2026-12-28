package dev.relay.config;

import dev.relay.model.Failure;
import dev.relay.model.Model;
import dev.relay.model.Team;
import java.util.*;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
public class Settings {
  public static final JsonMapper JSON = JsonMapper.builder().build();
  private final Environment env;
  public final boolean demo;
  public final boolean standalone;
  public static final Model SIMULATOR = new Model("relay-simulator", "Relay", 0, 0);
  private final String admin;
  public final List<Model> models;
  public final List<Team> teams;
  static final Set<String> PROVIDERS = Set.of("OpenAI", "Anthropic", "Groq", "Gemini", "Ollama");
  private final Set<String> disabled = new HashSet<>();
  public final double fx;
  static final String DEFAULT_MODELS =
      """
      [{"id":"gpt-4o","provider":"OpenAI","input":2.5,"output":10},
       {"id":"claude-sonnet-4-6","provider":"Anthropic","input":3,"output":15},
       {"id":"openai/gpt-oss-20b","provider":"Groq","input":0.17,"output":0.36},
       {"id":"gemini-3.5-flash-lite","provider":"Gemini","input":0.3,"output":2.5},
       {"id":"llama3.2","provider":"Ollama","input":0,"output":0},
       {"id":"gpt-4o-mini","provider":"OpenAI","input":0.15,"output":0.6}]
      """;

  public Settings(Environment env) {
    this.env = env;
    String mode = get("RELAY_MODE", "demo");
    if (!Set.of("demo", "live", "standalone").contains(mode))
      throw new IllegalArgumentException("Invalid RELAY_MODE");
    demo = mode.equals("demo");
    standalone = mode.equals("standalone");
    if (demo && Boolean.parseBoolean(get("RENDER", "false")))
      throw new IllegalStateException("Render deployments must use standalone or live mode");
    for (String name : get("RELAY_DISABLED_PROVIDERS", "").split(",")) {
      if (name.isBlank()) continue;
      if (!PROVIDERS.contains(name.trim()))
        throw new IllegalStateException("Unknown provider in RELAY_DISABLED_PROVIDERS");
      disabled.add(name.trim());
    }
    fx = Double.parseDouble(get("INR_PER_USD", "85"));
    admin = demo ? "" : get("RELAY_ADMIN_KEY", "");
    List<Model> catalog =
        List.of(
            JSON.readValue(
                demo ? DEFAULT_MODELS : get("RELAY_MODELS", DEFAULT_MODELS), Model[].class));
    teams =
        demo
            ? List.of(
                new Team("Engineering", "demo", 1000, 600),
                new Team("Product", "demo-product", 500, 120),
                new Team("Support", "demo-support", 400, 240),
                new Team("Marketing", "demo-marketing", 250, 60))
            : List.of(JSON.readValue(get("RELAY_TEAMS", "[]"), Team[].class));
    if (teams.isEmpty() || (!demo && admin.length() < 24) || !(fx > 0) || !Double.isFinite(fx))
      throw new IllegalStateException(
          "Configure RELAY_TEAMS, RELAY_ADMIN_KEY (24+ characters) and INR_PER_USD");
    Set<String> keys = new HashSet<>(List.of(admin));
    Set<String> names = new HashSet<>();
    for (Team t : teams) {
      if (!t.name().matches("[a-zA-Z0-9 _-]{1,40}")
          || !names.add(t.name())
          || !keys.add(t.key())
          || (!demo && t.key().length() < 24)
          || !(t.budget() > 0 && t.budget() <= 5_000_000)
          || t.rpm() < 1) throw new IllegalStateException("Invalid team config or duplicate key");
    }
    names.clear();
    for (Model m : catalog) {
      // Only Groq accepts a namespaced ID. It is a JSON field, never a URL path.
      boolean namespaced =
          "Groq".equals(m.provider())
              && m.id().matches("[a-zA-Z0-9_-]+/[a-zA-Z0-9_][a-zA-Z0-9._-]*");
      if (m.id().length() > 100
          || (!namespaced && !m.id().matches("[a-zA-Z0-9._:-]{1,100}"))
          || !names.add(m.id())
          || SIMULATOR.id().equals(m.id())
          || !PROVIDERS.contains(m.provider())
          || !(m.input() >= 0 && m.output() >= 0 && m.input() < 10000 && m.output() < 10000))
        throw new IllegalStateException("Invalid model configuration");
    }
    // A probe for the authenticated API before a provider is connected. Never a failover target.
    models = standalone && catalog.stream().noneMatch(this::enabled) ? List.of(SIMULATOR) : catalog;
  }

  public boolean inMemory() {
    return demo || standalone;
  }

  public String get(String key, String fallback) {
    String value = env.getProperty(key);
    return value == null || value.isBlank() ? fallback : value;
  }

  public String url(String provider) {
    String fallback =
        switch (provider) {
          case "OpenAI" -> "https://api.openai.com";
          case "Anthropic" -> "https://api.anthropic.com";
          case "Groq" -> "https://api.groq.com";
          case "Gemini" -> "https://generativelanguage.googleapis.com";
          default -> "";
        };
    return get(provider.toUpperCase(Locale.ROOT) + "_URL", fallback).replaceAll("/+$", "");
  }

  public String key(String provider) {
    return get(provider.toUpperCase(Locale.ROOT) + "_API_KEY", "");
  }

  public boolean enabled(Model m) {
    if (m == SIMULATOR) return standalone;
    if (disabled.contains(m.provider())) return false;
    return demo
        || (!url(m.provider()).isEmpty()
            && (m.provider().equals("Ollama") || !key(m.provider()).isEmpty()));
  }

  public Model model(String id) {
    return models.stream()
        .filter(m -> m.id().equals(id))
        .findFirst()
        .orElseThrow(() -> new Failure(400, "Unknown model"));
  }

  public Team team(String name) {
    return teams.stream()
        .filter(t -> t.name().equals(name))
        .findFirst()
        .orElseThrow(() -> new Failure(400, "Unknown team"));
  }
}
