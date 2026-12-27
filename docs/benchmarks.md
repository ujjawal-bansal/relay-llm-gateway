# Benchmark results

These measurements apply to the linked builds. Run the [capacity workflow](../.github/workflows/stream-capacity.yml) on a new revision to measure its performance.

**Relay completed 5,000 simultaneous SSE streams with zero HTTP failures and 3.84 ms p99 request overhead** in a [GitHub Actions run with a 15 ms gate](https://github.com/ujjawal-bansal/relay-llm-gateway/actions/runs/52085645949). The test ran on a four-vCPU Ubuntu runner with Java 25, k6 1.2.3, a local streaming provider fixture, Redis, Kafka and PostgreSQL with pgvector. It measures the warmed gateway on one host. Internet latency, real model inference and provider quotas are outside this test.

| GitHub runner | Median | p95 | p99 | Ordered updates | Completed streams |
| --- | ---: | ---: | ---: | ---: | ---: |
| [First measurement](../load/results-5000-actions.txt) | 2.89 ms | 3.84 ms | 4.88 ms | 20,000 | 5,000 |
| [15 ms gate enabled](../load/results-5000-actions-gated.txt) | 2.11 ms | 2.91 ms | 3.84 ms | 20,000 | 5,000 |

For each request, k6 measured elapsed time through the end of the HTTP body and subtracted the fixture’s hold time. The resulting overhead includes connection setup, client scheduling, routing and budget checks. The gateway ran in live mode with cache and fallback disabled. After 800 warmups, the gated run opened 74.97 streams/s. The gateway and fixture each reported 5,000 open streams on three checks. The fixture sent 981.6 updates/s across all streams. Every response contained usage and `[DONE]`. PostgreSQL retained 5,800 rows and Redis matched their USD 0.232 synthetic cost.

To repeat the gated run, choose **Actions → Measure 5000 concurrent streams → Run workflow**, select `k6` and `warm-even`, and enable the 15 ms check. The [measurement design](adr/006-stream-measurement.md) covers the fixture, timing boundaries and distinct Node client test. The results are sensitive to host resources and workload. The shared two-vCPU runs below exceeded the same threshold.

### 5,000 simultaneous streams on the shared Cloud host

The following local tests ran with Java 25 on a shared two-vCPU, 8 GiB Linux machine. Use Node 22.12+ with a high file descriptor limit for both Node and Java. Both harnesses start their own Docker dependencies and require no commercial credentials.

With k6 1.2.3 the [connection test](../load/held-streams.js) completed **5,000 of 5,000** requests with zero HTTP failures. The gateway and provider both reported 5,000 open streams on three checks. k6 recorded the same peak and verified 20,000 ordered updates, exact token usage and a terminal marker on every stream. See the [raw results](../load/results-5000-k6.txt).

| Time after subtracting the provider hold | Median | p95 | p99 |
| --- | ---: | ---: | ---: |
| Whole request including setup and client scheduling | 6.65 ms | 17.04 ms | **43.51 ms** |
| k6 HTTP sending, waiting and receiving | 6.06 ms | 15.24 ms | 39.88 ms |

One k6 virtual user issued asynchronous requests with connection reuse disabled. The test measured concurrent sockets independently of the virtual user count. k6 opened 73.27 streams/s and the fixture sent 931.9 updates/s across all connections. Node handled the 800 warmup requests. PostgreSQL retained all 5,800 logs and the Redis balance agreed with their $0.232 synthetic cost. k6 buffers the response body, so it can verify every event after completion. The separate Node client below measures event delivery latency in flight. In negative checks, the driver rejected an out-of-order event and the harness failed a 16-request run with a deliberately low 0.001 ms limit, even though every response and charge was correct.

To reproduce, install k6 on `PATH` alongside Java, Maven, Node and Docker. The following command collects a report. Prefix it with `P99_MS=15` to reject the result if whole-request p99 reaches 15 ms.

```sh
CAPACITY_DRIVER=k6 STREAMS=5000 PULSE_ROUNDS=4 WARMUP_STREAMS=800 OPEN_BATCH=1 CLOSE_BATCH=1 \
  mvn -Dtest=CapacityIT -DargLine="-Xmx2500m -XX:TieredStopAtLevel=1 -XX:+UseZGC" test
```

### Repeatability and CPU affinity

The same 5,000-stream k6 schedule produced different tail latencies on the shared Cloud host. All three runs below completed every stream and verified the full request ledger. Whole-request overhead includes connection setup and client scheduling.

| Configuration | Median | p95 | p99 | JVM RSS with 5,000 streams |
| --- | ---: | ---: | ---: | ---: |
| [JDK, normal scheduling](../load/results-5000-jdk.txt) | 6.44 ms | 13.63 ms | 29.35 ms | 1,453,564 KiB |
| [Apache Classic trial](../load/results-5000-classic.txt) | 5.81 ms | 12.78 ms | 30.39 ms | 1,466,864 KiB |
| [JDK, affinity to CPUs 0 and 1](../load/results-5000-affinity.txt) | 6.67 ms | 14.03 ms | 42.48 ms | 1,457,016 KiB |

The [HTTP client decision](adr/007-provider-http-client.md) explains why Relay keeps the JDK implementation. CPU affinity also stays at the host default. The machine exposed three logical CPUs with a two-CPU quota. For the affinity trial, `taskset -c 0,1` preceded `mvn` in the k6 command above. This restricted the test JVM, Node and k6. Docker services remained under the original scheduler policy. The extra JVM option for these three runs was `-Xlog:gc,safepoint:file=target/capacity-gc.log:time`.

On Linux, the test reports JVM resident memory when all streams are open and cgroup CPU usage across the measured requests where available. The profiler sampled 18 throttled periods in the normal JDK run and six in the affinity run. Reducing throttling did not produce a lower p99 in this comparison. Each configuration ran once in this series. These measurements cannot establish a single cause for the latency spikes.

### Warmed gateway with the Node client

The gateway now finishes successful HTTP responses before sending analytics and allows Kafka to batch events for 40 ms. The test opens one connection at a time, up to 80 per second, after 800 short warmup requests. It holds 5,000 connections, delivers four numbered updates per connection and releases up to 100 connections per second. Each of the 5,000 responses must include usage and `[DONE]`.

| Warmed run | Updates | Delivery p99 | Before provider p99 | After provider p99 | Overhead p50 | Overhead p95 | Overhead p99 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| [Previous build](../load/results-5000-warm.txt) | 20,000 | 4.90 ms | 14.67 ms | 32.96 ms | 8.03 ms | 14.82 ms | 47.46 ms |
| [New build](../load/results-5000-completion.txt) | 20,000 | 5.09 ms | 14.06 ms | 10.60 ms | 6.01 ms | 11.46 ms | 29.98 ms |
| [New build, repeat](../load/results-5000-reconciled.txt) | 20,000 | 6.01 ms | 25.01 ms | 8.87 ms | 6.70 ms | 13.39 ms | 37.16 ms |

Both new runs used Java 25, ZGC and a 2,500 MB heap cap. They opened 76.85 and 76.30 streams per second and delivered 969.0 and 966.3 updates per second in aggregate. That works out to roughly one update every five seconds for each active stream. The repeat run added connection timing and, after measurement, verified every saved request. PostgreSQL held 5,800 successful rows, including 800 warmups. For the synthetic token counts and configured rates, both the PostgreSQL records and Redis ledger totaled $0.232. No commercial service was called.

The repeat measured 5.37 ms at p99 for client connection setup and 19.34 ms at p99 from the client connecting to the provider reading the request. The first run of the new build measured 0.58 ms at p99 from the completion marker to HTTP response end. The after-provider measurement also includes delivery of the last content event, usage processing and Redis settlement. The request overhead is each client's elapsed time less the fixture's hold time. Individual phase percentiles can come from different requests. The change in results cannot isolate the effects of the new response handling, Kafka batching and run-to-run variation.

```sh
STREAMS=5000 PULSE_ROUNDS=4 WARMUP_STREAMS=800 OPEN_BATCH=1 CLOSE_BATCH=1 \
  mvn -Dtest=CapacityIT -DargLine="-Xmx2500m -XX:TieredStopAtLevel=1 -XX:+UseZGC" test
```

Add `P99_MS=15` to enforce the request overhead target. The [manual GitHub Actions workflow](../.github/workflows/stream-capacity.yml) offers a choice of `k6` or `node` clients and `warm-even` or `cold-bursts` schedules and retains the timing report even on a threshold failure.

<details>
<summary>Earlier connection, collector and startup measurements</summary>

### Simultaneous connections

The [capacity test](../src/test/java/dev/relay/CapacityIT.java) uses a [Node client and SSE provider](../load/concurrent.mjs) on loopback. It opens up to 80 streams per second. After the first token on every connection, it compares the client's open count, the gateway's Prometheus gauge and the provider's pending count. All three must match twice, five seconds apart. It then releases ten streams every 100 ms and checks usage and `[DONE]` on every response. The upstream timeout is 240 seconds for this test.

| Run | Verified active | Completed | Median | p95 | p99 |
| --- | ---: | ---: | ---: | ---: | ---: |
| [Initial run](../load/results-5000.txt) | 5,000 | 5,000 | 20.77 ms | 99.61 ms | 634.35 ms |
| [C1 JVM run](../load/results-5000-c1.txt) | 5,000 | 5,000 | 21.54 ms | 86.24 ms | 396.09 ms |

Times are per-request wall time minus the measured interval held open by the fixture. They include local TCP, the client, gateway processing, scheduling and JVM warmup. In these two historical runs, the fixture held streams idle between the first delta and release. The second run also included logging and cache changes, so it cannot isolate the effect of compiler settings.

```sh
STREAMS=5000 mvn -Dtest=CapacityIT -DargLine="-Xmx2500m" test
STREAMS=5000 mvn -Dtest=CapacityIT -DargLine="-Xmx2500m -XX:TieredStopAtLevel=1" test
```

### Delivery with 5,000 active streams

With `PULSE_ROUNDS=4`, the fixture sends 20,000 numbered content updates after all streams have opened. It sends ten updates at a time, waits 10 ms between batches, and verifies the active count a third time after every update has arrived. The client checks order on every connection. The provider and client read the same monotonic clock. This is a paced aggregate workload with about five seconds between updates on each individual connection.

| Run | Streams completed | Updates delivered | Updates/s | Delivery p99 | First delta p99 | Request overhead p99 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| [G1](../load/results-5000-active.txt) | 5,000 | 20,000 | 971.2 | 6.88 ms | 462.72 ms | 396.03 ms |
| [ZGC](../load/results-5000-zgc.txt) | 5,000 | 20,000 | 971.2 | 5.01 ms | 267.91 ms | 188.23 ms |

Delivery time starts at the provider's write and ends when the client sees the complete event. First-delta latency includes connection setup from the client. Request overhead includes request setup and completion, and subtracts the provider's whole hold interval, including the delivery rounds. These intervals can overlap. See the [measurement design](adr/006-stream-measurement.md) for interpretation.

The ZGC run had lower p99 and a slightly higher median request overhead, 23.29 ms versus 20.08 ms. The first 1,000 requests in the ZGC run had 727.98 ms p99 overhead. Later groups of 1,000 ranged from 54.91 to 111.49 ms at p99. Startup contributed to the long tail, and the 15 ms goal remained out of reach throughout the ramp. This is one observation per collector. Repeat the workload on the deployment hardware before selecting JVM flags.

```sh
STREAMS=5000 PULSE_ROUNDS=4 mvn -Dtest=CapacityIT -DargLine="-Xmx2500m -XX:TieredStopAtLevel=1 -Xlog:gc:file=target/g1.log" test
STREAMS=5000 PULSE_ROUNDS=4 mvn -Dtest=CapacityIT -DargLine="-Xmx2500m -XX:TieredStopAtLevel=1 -XX:+UseZGC -Xlog:gc:file=target/zgc.log" test
```

### Cold and warmed schedules on the previous build

The [cold run](../load/results-5000-cold.txt) opened eight requests per batch and finished ten at a time. All 5,000 streams completed with usage and a terminal marker. Timed update delivery had a p99 of 5.73 ms. Request overhead was 38.58 ms at p95 and 122.00 ms at p99. The local workflow correctly failed the 15 ms gate. The before-provider and after-provider p99s were 99.77 and 29.83 ms.

In the [warmed run](../load/results-5000-warm.txt), 800 short completions preceded 5,000 measured streams. The client opened connections individually at an observed 76.62/s and released them individually at up to 100/s. Three budget admissions and 19 settlements exceeded 15 ms. Admission averaged 1.14 ms and settlement averaged 1.61 ms. These runs changed both warmup and arrival patterns, so they cannot establish the effect of warmup alone.

</details>

### Sustained token delivery with k6

The [k6 script](../load/streams.js) drives a [local SSE fixture](../src/test/java/dev/relay/BenchmarkIT.java) that flushes 20 deltas 50 ms apart and reports its generation interval in the final content marker. The first three runs predate the Redis script caching change. The fourth used the revised HTTP response handling and Kafka batching. k6 1.2.3 ran a 20-second warmup followed by a 40-second measurement at 32 virtual users. Each request must return HTTP 200, all deltas, usage, a timing marker and a terminal frame. An integration test separately requires the client to acknowledge the first delta before the provider emits its second.

| Run | Completed | HTTP failures | Passed checks | Streams/s | Median | p95 | p99 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| [Earlier](../load/results-32vu.txt) | 1,217 | 0 | 3,651 / 3,651 | 29.67 | 20.02 ms | 132.96 ms | 229.38 ms |
| [Previous](../load/results-32vu-current.txt) | 1,248 | 0 | 3,744 / 3,744 | 30.68 | 13.06 ms | 56.79 ms | 126.17 ms |
| [Pre-batching](../load/results-32vu-latest.txt) | 1,248 | 0 | 3,744 / 3,744 | 30.50 | 12.83 ms | 74.74 ms | 162.77 ms |
| [Batched build](../load/results-32vu-completion.txt) | 1,258 | 0 | 3,774 / 3,774 | 30.68 | 10.65 ms | 60.66 ms | 104.62 ms |

Overhead is k6 HTTP request duration minus that request's measured fixture generation interval. It includes client, network and scheduling effects. The latest end-to-end p99 was 1.11 seconds. This workload creates and finishes short streams continuously, with 20 timed content writes per second on each active stream. Its p99 is a separate result from the long-lived 5,000-connection test above. A single run per revision on this shared machine cannot establish a speedup. A virtual user can be between requests, so the count is distinct from simultaneously open sockets.

```sh
WARMUP_VUS=32 WARMUP=20s VUS=32 DURATION=40s mvn -Dtest=BenchmarkIT test
```

The following is an unmeasured sustained stress test with 5,000 virtual users for a larger machine with k6 on PATH. It fails when p99 is 15 ms or higher. Verify active streams independently and account for generator saturation before drawing conclusions.

```sh
WARMUP_VUS=250 WARMUP=30s VUS=5000 DURATION=2m P99_MS=15 mvn -Dtest=BenchmarkIT test
```
