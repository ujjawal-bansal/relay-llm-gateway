package dev.relay.model;

public record Experiment(String name, int control, int variant, int percent) {}
