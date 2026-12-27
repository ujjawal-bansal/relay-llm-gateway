package dev.relay.model;

public record Model(String id, String provider, double input, double output) {
  public long cost(int in, int out) {
    // Prices are USD per million tokens. Use integer nanodollars in the ledger.
    return Math.round(1000 * (in * input + out * output));
  }
}
