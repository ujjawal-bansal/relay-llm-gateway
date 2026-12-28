package dev.relay.service;

import static dev.relay.config.Settings.JSON;

import dev.relay.config.Settings;
import dev.relay.model.Entry;
import dev.relay.repository.RequestRepository;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.*;
import org.apache.kafka.clients.consumer.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.serialization.*;
import org.springframework.stereotype.Service;

@Service
public class Ingestion implements RequestLog {
  private static final String TOPIC = "relay-requests";
  private final RequestRepository store;
  private final LiveUpdates feed;
  private final KafkaProducer<String, String> producer;
  private volatile boolean running = true;
  private Thread worker;
  private static final System.Logger log = System.getLogger("ingestion");

  Ingestion(Settings cfg, RequestRepository store, LiveUpdates feed) {
    this.store = store;
    this.feed = feed;
    if (cfg.inMemory()) {
      producer = null;
      return;
    }
    String brokers = cfg.get("KAFKA_SERVERS", "localhost:9092");
    producer =
        new KafkaProducer<>(
            Map.of(
                "bootstrap.servers",
                brokers,
                "acks",
                "all",
                // Group short requests to reduce broker and database commits.
                "linger.ms",
                40,
                "max.block.ms",
                1000,
                "max.request.size",
                4194304),
            new StringSerializer(),
            new StringSerializer());
    worker = Thread.startVirtualThread(() -> consume(brokers));
  }

  private void consume(String brokers) {
    while (running) {
      try (var consumer =
          new KafkaConsumer<>(
              Map.of(
                  "bootstrap.servers",
                  brokers,
                  "group.id",
                  "relay-pg",
                  "auto.offset.reset",
                  "earliest",
                  "enable.auto.commit",
                  false,
                  "max.poll.records",
                  100),
              new StringDeserializer(),
              new StringDeserializer())) {
        consumer.subscribe(List.of(TOPIC));
        while (running) {
          var records = consumer.poll(Duration.ofSeconds(1));
          if (records.isEmpty()) continue;
          var entries = new ArrayList<Entry>(records.count());
          for (var record : records) entries.add(JSON.readValue(record.value(), Entry.class));
          store.saveBatch(entries);
          entries.forEach(feed::publish);
          consumer.commitSync();
        }
      } catch (Exception e) {
        log.log(System.Logger.Level.WARNING, "Log consumer retrying uncommitted records", e);
        try {
          Thread.sleep(2000);
        } catch (InterruptedException ignored) {
          return;
        }
      }
    }
  }

  private void persist(Entry entry) {
    store.save(entry);
    feed.publish(entry);
  }

  @Override
  public void record(Entry entry) {
    if (producer == null) {
      persist(entry);
      return;
    }
    try {
      producer.send(
          new ProducerRecord<>(TOPIC, entry.id(), JSON.writeValueAsString(entry)),
          (metadata, error) -> {
            if (error != null) Thread.startVirtualThread(() -> persist(entry));
          });
    } catch (RuntimeException e) {
      persist(entry);
    }
  }

  @PreDestroy
  void stop() {
    if (producer != null) producer.close(Duration.ofSeconds(5));
    running = false;
    if (worker != null)
      try {
        worker.join(5000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
  }
}
