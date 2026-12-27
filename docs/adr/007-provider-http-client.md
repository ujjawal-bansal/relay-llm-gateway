# 007 · Keep the JDK client for local provider streams

**Accepted.** Use the same JDK HTTP client for local and hosted chat providers. Leave HTTP/1.1 enabled directly on cleartext connections and negotiate HTTP/2 over HTTPS. Keep the per-request deadline in force while reading the body. Refuse redirects so a model request and its provider credential stay on the configured route.

## Experiment

We tried Apache HttpClient 5.5.2 Classic for cleartext HTTP calls. It performed blocking reads on the request virtual thread, using a pool sized to the gateway connection limit. The candidate disabled automatic retries, redirects, cookies and response compression. It cancelled unfinished bodies on a terminal marker or disconnect. HTTPS still used the JDK client.

Both runs used Java 25, ZGC, a 2,500 MB heap cap, C1 compilation and the same local k6 workload. After 800 warmup calls, the client opened 5,000 simultaneous streams, checked 20,000 numbered events and finished all 5,000 requests. Redis and PostgreSQL matched on all 5,800 charges, including warmup. The simulator reported identical usage for every request. The gateway, load generator and backing services shared a two-CPU quota.

| Cleartext transport | Median overhead | p95 | p99 | JVM RSS at 5,000 streams |
| --- | ---: | ---: | ---: | ---: |
| [JDK client](../../load/results-5000-jdk.txt) | 6.44 ms | 13.63 ms | 29.35 ms | 1,453,564 KiB |
| [Apache Classic experiment](../../load/results-5000-classic.txt) | 5.81 ms | 12.78 ms | 30.39 ms | 1,466,864 KiB |

These are single observations. The earlier [JDK run](../../load/results-5000-k6.txt) measured 43.51 ms at p99. Host scheduling, garbage collection, load generator activity and database contention all contribute to variability. The RSS values are Linux process snapshots taken when all streams were held open.

## Decision

The experiment lowered the median by 0.63 ms. We found no evidence of improvement at the 99th percentile or in memory use. Supporting two transports would also require two implementations of cancellation, pooling and timeout behavior. The release therefore keeps the JDK implementation. The experimental dependency is absent from the build.

[Transport tests](../../src/test/java/dev/relay/service/TransportTest.java) cover an untrusted HTTPS server, a trusted HTTPS stream, stalled content after the first event, HTTP redirects and completion before the provider closes its socket. See the [measurement protocol](006-stream-measurement.md) for the definitions of overhead and concurrency.
