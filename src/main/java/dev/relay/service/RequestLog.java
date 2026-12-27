package dev.relay.service;

import dev.relay.model.Entry;

public interface RequestLog {
  void record(Entry entry);
}
