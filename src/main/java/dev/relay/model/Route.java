package dev.relay.model;

public record Route(Model model, boolean enabled, int health, String circuit) {}
