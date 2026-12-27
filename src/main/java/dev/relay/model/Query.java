package dev.relay.model;

import java.util.List;

public record Query(
    List<Message> messages, int max, double temperature, String prompt, int version) {}
