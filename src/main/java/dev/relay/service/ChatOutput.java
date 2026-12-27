package dev.relay.service;

/** A single completion. Only the web adapter knows the wire format. */
public interface ChatOutput {
  void begin(String id, long created, int version, boolean stream);

  void cache(String outcome);

  void model(String id);

  void delta(String text, int estimatedTokens, double estimatedCost);

  record Result(
      String text,
      String finish,
      int input,
      int output,
      long cost,
      boolean estimated,
      String cache) {}

  void finish(Result result, boolean includeUsage);

  void error(int status, String reason);

  void close();
}
