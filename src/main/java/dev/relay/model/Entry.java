package dev.relay.model;

public record Entry(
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
