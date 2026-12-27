package dev.relay;

import java.util.List;

record Team(String name, String key, double budget, int rpm) {}

record Model(String id, String provider, double input, double output) {
  long cost(int in, int out) {
    // Prices are USD per million tokens. Use integer nanodollars in the ledger.
    return Math.round(1000 * (in * input + out * output));
  }
}

record Message(String role, String content) {}

record Prompt(String name, int version, String body, long created) {}

record Experiment(String name, int control, int variant, int percent) {}

record Query(List<Message> messages, int max, double temperature, String prompt, int version) {}

record Entry(
    String id,
    long time,
    String team,
    String model,
    String requested,
    int status,
    long latency,
    int input,
    int output,
    long cost,
    long saved,
    String cache,
    double score,
    int redactions,
    Query query,
    String response,
    String reason,
    boolean estimated) {}

record Match(String answer, int input, int output, double score) {}

record Rating(String id, int value) {}

record Route(Model model, boolean enabled, int health, String circuit) {}

class Failure extends RuntimeException {
  final int status;

  Failure(int status, String message) {
    super(message);
    this.status = status;
  }
}
