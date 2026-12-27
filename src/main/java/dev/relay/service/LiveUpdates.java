package dev.relay.service;

import dev.relay.model.Entry;

public interface LiveUpdates {
  void publish(Entry entry);
}
