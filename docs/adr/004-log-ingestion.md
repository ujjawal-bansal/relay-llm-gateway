# 004 · Decouple the request path from analytics

**Accepted.** Send a redacted event keyed by completion ID to Kafka. A consumer group writes into PostgreSQL and commits after persistence. A primary key and conflict handling make a repeated delivery safe for the database. A producer error falls back to a direct insert. No analytics read is part of the budget decision.

The gateway closes a successful HTTP response after reconciling its budget and finishing any cache write. The servlet handler then records the redacted event. A wait for Kafka metadata or a synchronous database fallback can occupy the handler, but the client can already observe the end of the response. An integration test pauses the log sink, reads the complete HTTP response and then verifies persistence after releasing the sink.

Kafka may accumulate records for up to 40 ms before sending a batch. This reduces the number of small broker and database writes at the cost of some dashboard delay. Broker backpressure and database latency can increase the delay further. The consumer batches PostgreSQL writes. The WebSocket on the consuming instance pushes persisted events, and other instances refresh from the database periodically. Browser clients deduplicate IDs. Signed console sessions use Redis for revocation, so reconnections can land on any instance with the same keys.

This is a single-broker development topology. It has no transactional outbox. A process crash between the completion and a successful publish, or concurrent database and broker outages, can lose analytics. Monitor lag and failed ingestion. A malformed event can stall its partition and should be quarantined operationally. Add replication and explicit retention controls before exposing real customer traffic.
