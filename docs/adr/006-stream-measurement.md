# 006 · Measure connection capacity and token delivery separately

**Accepted.** Split each request into phases in the capacity test. A single measurement cannot tell whether a slow request spent its time opening connections, forwarding content or settling the final charge.

| Interval | Starts | Ends |
| --- | --- | --- |
| First delta | The Node client starts a new request | The client receives the first content token |
| Before provider | The Node client starts a new request | The provider fixture has read the request and is about to start the stream |
| Client connection setup | The client starts its request | The client's TCP connection to Relay opens |
| Connected to provider request | That TCP connection opens | The provider finishes reading the request |
| After provider | The provider fixture starts sending the final content and usage | The Node client observes the end of the HTTP response |
| Final content delivery | The fixture starts its final write | The client parses the final content event |
| Final content to `[DONE]` | The client parses the final content event | The client parses the completion marker |
| HTTP end after `[DONE]` | The client parses the completion marker | The client sees HTTP response end |
| Timed delta delivery | The fixture writes a numbered content token during full concurrency | The client sees its complete SSE frame |
| Request overhead | The client starts a new request | Response end, less the interval between the fixture's first and final writes |

The Node client and provider share a monotonic clock. This avoids clock skew and includes socket, scheduling and client processing time. The generator competes with the gateway for CPU. Keep that limitation visible when comparing results from different machines.

The three intervals from the final write to HTTP response end divide the after-provider interval. A single TCP read can contain multiple events. These numbers include client parsing, and they cannot isolate a server operation such as budget settlement on their own.

For a single request, overhead equals the sum of the intervals before and after the provider. Compute percentiles on the individual totals. Adding separate p99s would combine times that can belong to different requests. The fixture takes both timestamps on the same clock and includes them in its final content marker. Real client responses do not include these benchmark timestamps.

For the original cold start leave `WARMUP_STREAMS` at zero. A positive value sends additional fully checked, short completions before measurement. After those responses finish, the client captures the cumulative admission and settlement timers. It subtracts those readings from the final values and requires one budget admission and one settlement for every measured completion. This invariant is specific to this fixture with successful requests, caching disabled and no fallback. In live traffic a cache hit can avoid a hold entirely, while a fallback may take two holds.

After measurement, the test allows up to 30 seconds for analytics to drain. It counts rows in the isolated PostgreSQL database and checks that every row has the expected team, model, success status and price. It compares the expected total with Redis. This check includes warmup calls because they also consume budget. The fixed fixture emits four input and three output tokens per request. Verification runs before the gateway stops, including when the p99 gate rejects a completed run.

The default arrival and release groups are eight requests every 100 ms at 80 starts per second and ten finishes every 100 ms. Set `OPEN_BATCH=1 CLOSE_BATCH=1` for individual arrivals and completions, preserving the nominal rates. The timer and client incur overhead, so the harness reports its observed opening rate. Keep warm and cold measurements separate.

The client opens new HTTP connections at a controlled rate. All connections must have received their first content delta before the test checks the client count, the gateway's active-stream gauge and the provider's pending set. Those counts must agree twice, five seconds apart. With timed updates enabled, the test checks all three counts again after every expected update has arrived. A missing sequence number fails the test. The provider releases requests gradually so that connection capacity can be measured independently of a synchronized completion burst.

Set `PULSE_ROUNDS` above zero to send updates. The default of zero reproduces the original held-open workload. `PULSES_PER_TICK` controls how many updates are sent before a 10 ms pause. Use the measured throughput, since scheduling and backpressure affect the actual rate. `P99_MS` applies to the full request overhead measurement. Passing an individual token latency threshold would be insufficient evidence for a request-level guarantee.

The gateway flushes each content delta as soon as the text is ready. It writes the terminal metadata, optional usage and completion marker together, retaining distinct SSE event boundaries. A smaller initial line buffer limits memory held by long-lived streams. HTTPS can negotiate HTTP/2. Local HTTP connections use HTTP/1.1 without an upgrade attempt.

The separate k6 benchmark uses a steady stream of 20 content tokens per request. It measures whole HTTP requests and checks the final response payload. Integration tests also block generation of the second content token until the client acknowledges the first, catching proxy buffering that an end-of-request check would miss.

## k6 at the connection barrier

`CAPACITY_DRIVER=k6` uses one k6 virtual user to start independent asynchronous HTTP requests. Every request uses a separate connection. Node still runs the controlled provider and the same warmup, takes the Prometheus readings, holds the barrier and releases the connections. The k6 process only receives the loopback URL and a test credential. It never needs a commercial provider key.

The client counts outstanding promises. At the barrier, the fixture counts pending requests and the gateway reports active streams. The three counts must reach the configured target. The provider and gateway must both maintain it across the hold period and the numbered updates. k6 buffers each HTTP body until completion. It verifies the complete sequence of events, response ID, selected model, stop frame, exact usage, uncached billing status and terminal marker. Use the Node driver to measure individual event delivery while streams are open.

The primary k6 value is elapsed time from starting the asynchronous request until the client resumes with the entire response, less the provider's measured hold time. This includes connection setup and client scheduling. k6 uses millisecond-resolution wall time for this interval. The provider uses a monotonic clock for its interval. Keep the host clock stable. The additional HTTP duration statistic uses k6's sending, waiting and receiving times, which exclude connection establishment. The optional threshold applies to the primary value before rounding. A failed check, missing stream, incorrect ledger or lost database record fails the test independently of the timing threshold.

## Linux resource measurements

On Linux the driver reads `VmRSS` and `Cpus_allowed_list` for its parent test JVM when the gateway and provider first reach the target. This snapshot includes the Spring application, test framework, JDBC and Kafka clients, native memory and JVM overhead. It excludes the separate load generator and database containers. It is neither a heap measurement nor a per-stream memory estimate.

When available, cgroup v2 `cpu.stat` counters are read after warmup and at the end of the measured responses. The report shows CPU time in core-seconds, the number of throttled periods and cumulative throttled milliseconds. These readings include all work in the same control group. Throttled time can accumulate across CPUs and is not an individual request delay. The harness omits readings when the platform does not expose the files. Resource readings never affect the pass conditions.
