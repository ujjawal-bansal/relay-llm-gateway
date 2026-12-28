# Develop and verify

Use JDK 25, Maven 3.9+, Node 22.12+ and Docker. Build the UI before packaging the executable JAR. The browser assets and API share a single origin.

```sh
(cd console && npm ci && npm run build)
mvn clean verify
python3 -m unittest scripts.test_smoke
java -jar target/relay-1.0.0.jar
```

For hot reload, start the gateway with `PORT=3100` and run `npm run dev` in `console`. Vite proxies `/v1`, `/console` and `/live` to that port.

`mvn test` runs unit tests and Docker-backed integration checks. Testcontainers starts pgvector, Redis and a native Kafka broker. The provider and embedding endpoints are local HTTP fixtures. No paid key is required. Docker-backed tests are skipped if Docker is unavailable. Use `mvn -Dtest=CoreTest,TransportTest,ChatResponseTest,LayerTest,StandaloneTest test` for the tests that run without Docker.

The [verification suite](../.github/workflows/verify.yml) includes **24 Java tests that run without Docker, 18 Docker-backed tests, 12 Python verification tests and 2 browser demo tests**. Coverage includes HTTP completion while analytics is blocked, eventual log persistence, live route verification, early token delivery, long Unicode frames, terminal frame ordering, chunked input limits, fallback, native provider translation, Redis admission, script cache recovery without duplicate charges, redaction, cache reuse, access control and monitoring.

The [layer test](../src/test/java/dev/relay/LayerTest.java) reads compiled Java classes. It rejects controllers that access repositories directly, services that import web code and repositories that depend on services. JDBC and Redis clients stay in the repository package. The chat service sends results through [ChatOutput](../src/main/java/dev/relay/service/ChatOutput.java). The [web adapter](../src/main/java/dev/relay/controller/ChatResponse.java) turns them into JSON or SSE. This keeps servlet objects out of routing and billing.

The [transport tests](../src/test/java/dev/relay/service/TransportTest.java) exercise an upstream stall after the first token, a provider that holds its socket open after `[DONE]`, and a redirect that must never replay a request. The HTTPS test uses the JDK's `keytool` to generate a temporary one-day certificate. It first verifies rejection of the untrusted server and then streams successfully with the test trust store. The test restores the JVM's default TLS context. No external API key is involved.

The multi-stage Docker build compiles the UI and gateway in separate Alpine 3.23 stages. It uses Node 24, Maven 3.9, JDK 25 and BuildKit package caches. The runtime image contains the executable JAR on a Java 25 JRE. In the Cloud environment, temporary build secrets supplied the proxy configuration and certificate trust stores for dependency downloads.

The [clean deployment run](https://github.com/ujjawal-bansal/relay-llm-gateway/actions/runs/52085878606/job/161053881897) extracted the self-hosted ZIP on a fresh runner and started the stock Compose images. Real Ollama generated a response. After stopping and restarting the stack, all three original request IDs remained in PostgreSQL. The next three requests produced a bypass and two hits against the persisted cache. Both starts passed the Prometheus scrape, Grafana data source and ten dashboard panel checks. [Reproduce the deployment check](deployment.md#verify-the-release-on-a-clean-machine).

An earlier local Compose check used native Kafka and bind-mounted Ollama, Prometheus and Grafana binaries to fit a smaller filesystem. It verified login, role-specific controls and logout in Chromium. The combined HTTPS and monitoring configuration passed Compose validation, and Caddy validated its configuration locally.

A follow-up monitoring check used the packaged gateway in demo mode, Prometheus and Grafana on loopback. All ten panel queries ran successfully through Grafana. Both budget panels returned data. The Redis-backed timing measurements below come from live mode with Testcontainers.

## Public browser demo

The [public demo](../public-demo/) is a separate Vite app. Its [simulator](../public-demo/src/demo.ts) handles playback, cache checks, mock token streams and simulated 429 errors inside each tab. It has no backend connection or real provider credentials. The [gateway console](../console/) uses HTTP and WebSocket connections to Spring Boot. Keep the public demo separate from that authenticated app.

```sh
cd public-demo
npm ci
npm test
npm run build
npm run dev
```

Deploy only `public-demo/dist/` to a static host. The Java Docker image excludes the demo. Its two Node tests load the simulator through Vite and check dashboard filters, request handling, privacy and tab isolation.

## Build a private release

After the console build and `mvn clean verify`, run the following with Python 3.10+. The [packaging script](../scripts/package.py) selects project files explicitly, checks the JAR for compiled UI assets and application classes, and writes the source ZIP, self-hosted ZIP, executable and checksums to `target/release/`. The CI workflow uses the same commands.

```sh
python3 scripts/package.py
cd target/release
sha256sum -c relay-SHA256SUMS.txt
```

The bundle excludes `.env`, `.secrets`, runtime data, browser dependencies and Docker volumes. Keep credentials outside application resources. Checksums detect damaged downloads. Authenticate releases separately before distributing them to other people.

## Architecture decisions

* [Virtual threads and stream boundaries](adr/001-virtual-threads.md)
* [Redis Lua, reservations and Bucket4j](adr/002-redis-lua.md)
* [Cache scope and quality](adr/003-semantic-cache.md)
* [Log delivery guarantees](adr/004-log-ingestion.md)
* [Console roles and session revocation](adr/005-console-access.md)
* [Streaming performance measurements](adr/006-stream-measurement.md)
* [Provider HTTP client comparison](adr/007-provider-http-client.md)

## Operational limits

- The sample Compose deployment uses one node per dependency. Use a trusted network, TLS, authenticated infrastructure, secret management, backups and explicit log retention in production. Keep the admin console private. It can inspect every team's redacted content and spend their budgets.
- The redactor recognizes common emails, phone formats, Aadhaar, PAN and payment-card patterns. It is heuristic and can miss unusual formats or over-mask numbers. Restoration depends on the provider preserving placeholders. Other confidential content can remain in PostgreSQL, Kafka and the cache. Use synthetic data for evaluation.
- Rate checks happen before generation. Budget reservations happen before each provider attempt, including fallback. Admission uses UTF-8 byte count plus a message allowance and output cap. Lost usage and uncertain timeouts can over-reserve. Hidden tokens, provider pricing changes and nonstandard billing can exceed estimates. Use provider-side spending controls as a second layer. Free cache hits can still be served after the budget is exhausted.
- Provider health and circuit breakers are per instance. The score starts at 100, drops 25 on qualifying failures and recovers 4 on success. The breaker opens at 50% failure over a 12-call window with at least four calls, then probes after 30 seconds.
- Analytics scan a bounded time range and compute nearest-rank p50 and p99 per bucket. At large scale, move these reads to rollups or an analytics store. See the ingestion ADR for delivery and multi-instance behavior.
