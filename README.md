# Relay · self-hosted LLM gateway

One OpenAI-compatible text chat endpoint for Groq, Gemini, Ollama, OpenAI and Anthropic. Relay translates native provider streams, tracks spend, applies team limits and exposes a React console for investigating requests.

Built with Java 25 virtual threads, Spring Boot 4 MVC, PostgreSQL with pgvector, Redis, Kafka and React with TypeScript. [Benchmark results](#benchmark) cover 5,000 open SSE connections and a separate sustained k6 workload. [Self-hosting instructions](docs/deployment.md) cover a private console, monitoring and an optional public HTTPS endpoint.

[5,000 simultaneous streams at 3.84 ms p99 overhead](#benchmark) on a warmed four-vCPU GitHub runner with a local provider fixture. [Build and self-hosted deployment checks](https://github.com/ujjawal-bansal/relay-llm-gateway/actions/runs/52085878606) include a restart with persisted logs, cache reuse and monitoring.

![Relay dashboard with sample traffic](docs/overview.png)

## Private self-hosting with Ollama

The `relay-self-hosted.zip` release includes the executable JAR, Compose services, source and a private deployment launcher. On a Linux machine with Docker Compose v2, Python 3.10+, OpenSSL and a POSIX shell, extract the archive and run the following from its `relay` directory.

```sh
python3 self-host up
```

This starts real local inference with a small CPU model, downloads missing model weights and checks uncached streaming with provider-reported usage before verifying cache reuse. The console is at **http://127.0.0.1:3000**. Sign in with the locally generated `RELAY_ADMIN_KEY` in `.env`. Grafana and Prometheus bind to loopback on ports 3100 and 9090. The private configuration disables commercial provider routes. Keep the directory private and retain `.env` for subsequent starts. Read the [private deployment instructions](docs/deployment.md#private-ollama-bundle) for remote access, requirements and shutdown.

## Try it without credentials

The included executable JAR needs Java 25. The demo uses in-memory state, generated history, simulated completions and a local word-vector cache. It makes no provider calls and has no console password. Keep it private and use synthetic input.

```sh
java -jar relay.jar
```

From a source checkout with Docker, build a demo with the same UI.

```sh
docker build -t relay .
docker run --rm -p 127.0.0.1:3000:3000 relay
```

Open **http://localhost:3000**. Click any row → **Replay in playground**, switch models, and run it. Enable the semantic cache and send the same nonsensitive request twice. Rate the second response and check **Semantic cache**. Demo changes disappear after restart.

## Connect an application

The OpenAI SDK can talk to Relay even if you have no OpenAI account. Set the SDK's `OPENAI_API_KEY` to your **Relay team key** in the client application and point its base URL at Relay. Use a model returned by `GET /v1/models`.

```sh
export OPENAI_BASE_URL=http://localhost:3000/v1
```

The app sends a **Relay team key**. Provider keys stay on the server. With those environment variables set, Python applications can use `OpenAI()` unchanged. The OpenAI Python SDK 2.54.0 passed model discovery, regular and streamed completions, final usage and HTTP 400 handling against the local demo.

A minimal streaming call in the demo uses `demo` as the Engineering team key.

```sh
curl -N http://localhost:3000/v1/chat/completions \
  -H 'Authorization: Bearer demo' -H 'Content-Type: application/json' \
  -d '{"model":"openai/gpt-oss-20b","messages":[{"role":"user","content":"Explain an LLM gateway"}],"stream":true,"stream_options":{"include_usage":true}}'
```

```python
from openai import OpenAI

client = OpenAI(base_url="http://localhost:3000/v1", api_key="demo")
for event in client.chat.completions.create(
    model="openai/gpt-oss-20b",
    messages=[{"role": "user", "content": "What is a token bucket?"}],
    stream=True,
    stream_options={"include_usage": True},
    extra_headers={"X-Relay-Cache": "true"},
):
    if event.choices:
        print(event.choices[0].delta.content or "", end="", flush=True)
```

## Groq without OpenAI or Anthropic billing

Groq hosts the open-weight GPT-OSS 20B model. Its ID `openai/gpt-oss-20b` names the model publisher. Relay sends this route to `https://api.groq.com/openai/v1/chat/completions` using **only** `GROQ_API_KEY`. Groq applies its own plan limits and billing. Relay estimates cost using the [Groq catalog](https://console.groq.com/docs/models) at USD 0.17 per million input tokens and USD 0.36 per million output tokens. The actual bill depends on the account.

1. For hosted inference, create a [Groq API key](https://console.groq.com/keys). Run `./configure` and set `GROQ_API_KEY` in the gateway's private `.env`. You can also set `GEMINI_API_KEY`.
2. New Compose configurations set `RELAY_DISABLED_PROVIDERS=OpenAI,Anthropic`. Add this line to an existing `.env` to opt out even when credentials are present. A disabled provider is excluded from model discovery, direct requests and fallback. A client still requesting `gpt-4o` or Claude receives HTTP 400. Select `openai/gpt-oss-20b` or another enabled model in the client.
3. Start the regular Compose stack below. Use [the private Ollama bundle](#private-self-hosting-with-ollama) for local inference without a cloud API key. It deliberately disables every hosted route.

An enabled Groq request can fall back to another enabled provider after a timeout or a 429 before output starts. Send `X-Relay-Fallback: false` to keep the request on Groq alone. To opt back into a disabled provider, remove its name from the list, supply its key and recreate the gateway.

## Live deployment with Docker Compose

Requirements include Docker Compose v2, a POSIX shell and OpenSSL. Run these commands in the repository root. The configuration script creates a private `.env` without replacing existing credentials.

```sh
./configure
# Edit .env and set GROQ_API_KEY or GEMINI_API_KEY.
docker compose up -d --build --wait
docker compose logs -f gateway
```

Sign into the console with a role key from `.env`. Use the `key` field from `RELAY_TEAMS` for SDK calls. The Compose gateway binds to loopback. PostgreSQL, Redis and Kafka have no published ports. `docker compose down` preserves the volumes.

| Console key | Workspace-wide access |
| --- | --- |
| `RELAY_VIEWER_KEY` | Aggregated analytics, team budgets and provider status |
| `RELAY_OPERATOR_KEY` | Viewer access plus logs, live events, ratings and replay against any team's budget |
| `RELAY_ADMIN_KEY` | Operator access plus prompt versions, experiments and the cache threshold |

Live mode issues a 30-minute JWT in an HttpOnly, SameSite Strict cookie. Logout revokes the session in Redis. The keys identify roles shared by staff. Use an identity provider if you need to audit individual users. Run `./configure` again after an upgrade to generate any missing keys. Keep `.env` and `.secrets/` private.

### Local generation and embeddings

To use the optional Ollama container, set `OLLAMA_URL=http://ollama:11434` in `.env`, then run the following. The pull commands download model weights. You can instead point `OLLAMA_URL` at a reachable existing server, or set only `EMBED_URL` to use a separate local embedding server.

```sh
docker compose --profile local up -d --build
docker compose exec ollama ollama pull llama3.2
docker compose exec ollama ollama pull nomic-embed-text
```

Use `llama3.2` as the chat model for local generation. To ensure requests stay local, omit external provider keys or disable fallback. For a host service, `localhost` inside the container means the container itself. Use a reachable private address such as `host.docker.internal` and check the service's bind address and firewall.

### Verify each route

For a credentialed CI check, use [Check live providers](.github/workflows/providers.yml) from **Actions → Run workflow** on `main`. Store `GROQ_API_KEY` or `GEMINI_API_KEY` under GitHub Actions repository secrets. Choose **Groq**, **Gemini** or **available** to check both when configured. The workflow has no references to OpenAI or Anthropic secrets. GitHub secrets apply only to CI. A self-hosted server needs its own private configuration.

Only a manual run of this workflow sends hosted requests. It uses one synthetic question per configured route, a 512-token output cap, no fallback or cache, and a fresh team with a USD 0.05 gateway budget per run. The summary reports token counts and catalog cost, omitting generated text. Use provider billing controls for account-wide limits. Rerunning the workflow can incur new charges.

Export a team key as `RELAY_KEY` in a private shell. The [smoke test](scripts/smoke.py) disables fallback, checks the actual model, parses SSE and requires content, token usage and a terminal frame. With `--cache` it repeats the call and requires an identical cached answer. Use configured model IDs only. Calling commercial models may incur charges.

```sh
python3 scripts/smoke.py --model llama3.2 --cache
python3 scripts/smoke.py --require-live --model openai/gpt-oss-20b --max-tokens 512
python3 scripts/smoke.py --require-live --model gemini-3.5-flash-lite --max-tokens 512
```

Use `--require-live` to check authenticated gateway mode and every requested model before sending a prompt. It then makes one uncached call per model, requires the requested route and rejects estimated usage. The gateway reports its mode in the `X-Relay-Mode` response header. A configured test endpoint can also return usage, so verify upstream URLs before treating a run as evidence of commercial service access. Run the cache check separately.

If a provider rejects a request, the smoke test can distinguish an exhausted quota (`insufficient_quota`), low prepaid balance (`insufficient_credits`) and a temporary rate limit (`rate_limit_exceeded`). The gateway reads at most 8 KiB plus one overflow byte for HTTP 400 and 429 responses and waits up to 500 ms for the error body, within the original timeout. Only fixed categories are returned. Unknown responses retain the status without provider text or account identifiers.

The latest live JAR check passed with a cache bypass, a miss and a hit against local Ollama. PostgreSQL persisted all three completions. The original Compose check used `smollm2:135m-instruct-q4_K_M` and `all-minilm` on CPU. A short question returned seven content deltas and 48 total tokens. The PostgreSQL log showed 10,128 ms on the miss and 504 ms when the repeat returned the same answer from pgvector. These are two observations on a shared machine. OpenAI, Anthropic and Gemini also have HTTP fixture coverage. The default Gemini route uses [Google’s recommended replacement for 2.5 Flash](https://ai.google.dev/gemini-api/docs/deprecations#gemini-2.5-flash-models) with [standard text pricing](https://ai.google.dev/gemini-api/docs/pricing#gemini-3.5-flash-lite).

The [live Gemini run](https://github.com/ujjawal-bansal/relay-llm-gateway/actions/runs/52085875379) returned an uncached SSE completion from `gemini-3.5-flash-lite` with 12 provider-reported tokens, a terminal marker and a catalog cost of USD 0.0000058. Catalog costs can differ from invoices, including where a provider applies free-tier credits.

For the small Ollama CPU model, set these three values in `.env`. This example replaces the model catalog with one local route. It records zero provider fees and excludes the hardware cost.

```dotenv
OLLAMA_URL=http://ollama:11434
EMBED_MODEL=all-minilm
RELAY_MODELS='[{"id":"smollm2:135m-instruct-q4_K_M","provider":"Ollama","input":0,"output":0}]'
```

```sh
docker compose --profile local up -d --build --wait
docker compose --profile local exec ollama ollama pull smollm2:135m-instruct-q4_K_M
docker compose --profile local exec ollama ollama pull all-minilm
# With RELAY_KEY set to the generated team key
python3 scripts/smoke.py --require-live --model smollm2:135m-instruct-q4_K_M
python3 scripts/smoke.py --model smollm2:135m-instruct-q4_K_M --cache
```

### Monitoring

```sh
docker compose -f compose.yaml -f compose.monitoring.yaml up -d --build --wait
```

Open Grafana at **http://localhost:3100** with `admin` and the generated `GRAFANA_PASSWORD`. The ten panels track active streams, request rates, status codes, request latency, time to first token, spend, cache activity, fallback, budget admission and settlement. Prometheus on **http://localhost:9090** scrapes the gateway with a separate bearer token. All three ports bind to loopback. Keep the file list and any profiles consistent for subsequent Compose commands.

### Settings

| Environment variable | Meaning |
| --- | --- |
| `RELAY_MODE` | `demo` by default. Compose explicitly uses `live`. |
| `RELAY_ADMIN_KEY`, `RELAY_OPERATOR_KEY`, `RELAY_VIEWER_KEY` | Distinct console credentials generated by `./configure`. |
| `RELAY_JWT_SECRET`, `RELAY_SECURE_COOKIES` | JWT signing key and optional forced Secure cookie flag for HTTPS. |
| `METRICS_KEY`, `GRAFANA_PASSWORD` | Scrape credential and initial Grafana admin password. |
| `RELAY_LOG_RETENTION_DAYS` | Days of PostgreSQL request history to retain. Zero, the default, disables automatic deletion. Shorter history also shortens analytics windows. |
| `RELAY_TEAMS` | JSON array of unique team names and secret keys. Each budget is monthly USD and each rpm value is a per-minute refill rate and burst capacity. |
| `INR_PER_USD` | Fixed INR display conversion, initially 85. Update to your accounting rate. |
| `RELAY_MODELS` | Optional JSON price catalog with model ID, provider, input and output USD per million tokens. See [defaults](src/main/java/dev/relay/Settings.java). Verify rates and model availability before use. |
| `RELAY_DISABLED_PROVIDERS` | Comma-separated provider names to disable. New `./configure` files skip OpenAI and Anthropic. Unset or empty leaves every configured provider eligible. |
| `GROQ_URL`, `OPENAI_URL`, `ANTHROPIC_URL`, `GEMINI_URL`, `OLLAMA_URL` | Trusted service roots without API paths. Provider-specific keys use the corresponding `_API_KEY` suffix. |
| `EMBED_URL`, `EMBED_MODEL` | Ollama root and embedding model for pgvector. Defaults to the Ollama chat root and `nomic-embed-text`. |
| `UPSTREAM_TIMEOUT_MS` | Per-attempt response deadline including streaming, default 60000. |
| `FALLBACK_PROVIDERS` | Comma-separated allowlist of provider names. Routes are ranked by health, then catalog order. |
| `DATABASE_URL`, `DB_USER`, `DB_PASSWORD`, `REDIS_URL`, `KAFKA_SERVERS` | JDBC PostgreSQL URL and credentials, Redis URI and Kafka bootstrap servers. Set by Compose. |
| `RELAY_PORT` | Local port published by Compose, default 3000. The native JAR uses `PORT`. |

Example additions to `.env` follow. Replace all illustrative keys with unique random secrets. For a ₹12,750 cap and a fixed rate of ₹85 per dollar, configure a $150 budget.

```dotenv
RELAY_TEAMS='[{"name":"Engineering","key":"replace-with-a-random-team-secret","budget":150,"rpm":120},{"name":"Support","key":"replace-with-another-random-secret","budget":80,"rpm":60}]'
RELAY_MODELS='[{"id":"openai/gpt-oss-20b","provider":"Groq","input":0.17,"output":0.36},{"id":"gemini-3.5-flash-lite","provider":"Gemini","input":0.3,"output":2.5}]'
```

Recreate the gateway after changing server settings. Keep team names stable because they identify accounting and cache partitions. Changing the password in `.env` alone does not rotate an existing PostgreSQL role.

## API and behavior

| Interface | Behavior |
| --- | --- |
| `GET /v1/models` | Lists enabled catalog entries. |
| `POST /v1/chat/completions` | Single text answer. Supports system, user and assistant string messages ending with a user turn. Accepts temperature 0–1, max_tokens or max_completion_tokens 1–16384, stream and stream_options.include_usage. |
| `POST /v1/ratings` | Send `{"id":"chatcmpl-…","value":1}` or -1 using the originating team key. Retry a pending 404 after log ingestion. |
| `X-Relay-Cache: true` | Opt into 24-hour semantic reuse. A missing embedding service, failure or detected PII bypasses reuse. |
| `X-Relay-Fallback: false` | Require the original provider. Otherwise one retry can use another configured provider. |
| `/console/*`, `/live` | Role-protected console APIs. The same-origin WebSocket is available to operators and administrators. |
| `GET /healthz`, `GET /metrics` | HTTP liveness and bearer-protected Prometheus metrics. |

The compatibility surface is text Chat Completions. Tools, images, multiple candidates, the Responses API and provider-specific options are outside this implementation. The gateway projects recognized fields onto each provider's native request. Unsupported top-level options are rejected.

Authenticated API responses identify the mode in `X-Relay-Mode`. Chat responses identify the completion in `X-Request-Id`, actual model in `X-Relay-Model`, cache disposition in `X-Relay-Cache`, and selected prompt version in `X-Relay-Prompt-Version`. Streaming uses OpenAI-shaped SSE data frames. Each content delta has a `relay` estimate based on character count. A final usage frame, when requested, carries provider counts if available and the ledger charge. Missing live usage retains the full reservation. A failure after output begins emits a stream error without `[DONE]`. Clients should treat that completion as incomplete.

### Prompt versions and feedback

In **Prompts**, create two versions of a system instruction and save a traffic split. Use `extra_body={"relay_prompt":"support-reply"}` with the Python SDK. Provide a stable, opaque `user` identifier for consistent assignment. Without it each request gets a new assignment. Pin a version with `"relay_version":2`. Without a split or a pin, the newest version wins. Compare total cost, average latency and positive or negative ratings by version. Replays send the stored, redacted message list, including its rendered system instruction.

The cache starts at cosine similarity 0.95. The hit-rate denominator includes eligible hits and misses. Savings use the original token counts at configured prices and exclude embedding costs. Mark cached responses correct or incorrect in request details. Compare the reviewed error rate and hit rate across equivalent windows and record sample sizes before adjusting the threshold. No reviews means unknown accuracy.

### Cache quality experiment

The [replay script](eval/cache_quality.py) checks whether an answer to the first prompt in a labeled pair is safe to reuse for the second. It uses 384-dimensional Ollama `all-minilm` embeddings. A wrong hit means the pair was labeled unsafe for reuse. This measures matching errors. It does not grade the answer itself.

**At the same 0.95 threshold**, the revised [guards](src/main/resources/cache-guards.regex) retained all 66 correct hits and blocked the previous 17 wrong hits across these 168 synthetic pairs. Both policies missed 18 of the 84 safe pairs. The comparison uses the same vectors for both policies. The [previous rules](https://github.com/ujjawal-bansal/relay-llm-gateway/blob/21314805c7bd3f09d7b95b2a4292e8793ca674af/src/main/resources/cache-guards.regex) and current rules both require an ordered match of selected terms before applying cosine similarity.

| Dataset | Pairs | Previous correct / wrong hits | Current correct / wrong hits | Current missed safe pairs |
| --- | ---: | ---: | ---: | ---: |
| [Original tuning](eval/results.txt) | 40 | 14 / 0 | 14 / 0 | 6 |
| [Original holdout, now a regression test](eval/holdout-results.txt) | 16 | 5 / 1 | 5 / 0 | 3 |
| [Additional development cases](eval/challenge-results.txt) | 80 | 35 / 12 | 35 / 0 | 5 |
| [Fresh validation](eval/validation-results.txt) | 32 | 12 / 4 | 12 / 0 | 4 |

The original failure paired ascending and descending sort orders at 0.9509 similarity. Raising the cutoff to 0.97 alone would lose a correct hit on that set. A reversed transfer direction scored 0.9986. The updated rules check direction, comparison operators, permissions, units, calendar terms and other selected distinctions. The development cases include the examples used to refine these rules. Only the last 32 pairs were evaluated after the final rules were fixed.

Zero observed wrong hits on a small English sample is not a production guarantee. Test your own traffic and embedding model. Keep caching off for high-impact answers, use a stable opaque `user` for isolation, and review cache hits in **Semantic cache**. The upgrade changes the cache scope, so prior entries will miss until replaced and expire normally within 24 hours.

Run from a Git checkout with Python 3.10+ and local Ollama on port 11434. Omit `--baseline` to evaluate only the current policy from a release ZIP.

```sh
ollama pull all-minilm
baseline=$(mktemp)
git show 21314805c7bd3f09d7b95b2a4292e8793ca674af:src/main/resources/cache-guards.regex > "$baseline"
for pairs in cache-pairs.tsv holdout.tsv challenge.tsv validation.tsv; do
  python3 eval/cache_quality.py --pairs "$pairs" --baseline "$baseline"
done
```

## Architecture

```text
SDK → Spring MVC virtual thread → team auth → prompt selection → PII mask
    → Redis rate check → optional Ollama embedding + pgvector lookup
    → budget hold → Resilience4j route → provider HTTP stream
    ← normalized SSE + restored placeholders + usage
                       │
                redacted event → Kafka → PostgreSQL → WebSocket + console
```

* [Virtual threads and stream boundaries](docs/adr/001-virtual-threads.md)
* [Redis Lua, reservations and Bucket4j](docs/adr/002-redis-lua.md)
* [Cache scope and quality](docs/adr/003-semantic-cache.md)
* [Log delivery guarantees](docs/adr/004-log-ingestion.md)
* [Console roles and session revocation](docs/adr/005-console-access.md)
* [Streaming performance measurements](docs/adr/006-stream-measurement.md)
* [Provider HTTP client comparison](docs/adr/007-provider-http-client.md)

### Operational limits

- The sample Compose deployment uses one node per dependency. Use a trusted network, TLS, authenticated infrastructure, secret management, backups and explicit log retention in production. Keep the admin console private. It can inspect every team's redacted content and spend their budgets.
- The redactor recognizes common emails, phone formats, Aadhaar, PAN and payment-card patterns. It is heuristic and can miss unusual formats or over-mask numbers. Restoration depends on the provider preserving placeholders. Other confidential content can remain in PostgreSQL, Kafka and the cache. Use synthetic data for evaluation.
- Rate checks happen before generation. Budget reservations happen before each provider attempt, including fallback. Admission uses UTF-8 byte count plus a message allowance and output cap. Lost usage and uncertain timeouts can over-reserve. Hidden tokens, provider pricing changes and nonstandard billing can exceed estimates. Use provider-side spending controls as a second layer. Free cache hits can still be served after the budget is exhausted.
- Provider health and circuit breakers are per instance. The score starts at 100, drops 25 on qualifying failures and recovers 4 on success. The breaker opens at 50% failure over a 12-call window with at least four calls, then probes after 30 seconds.
- Analytics scan a bounded time range and compute nearest-rank p50 and p99 per bucket. At large scale, move these reads to rollups or an analytics store. See the ingestion ADR for delivery and multi-instance behavior.

## Develop and verify

Use JDK 25, Maven 3.9+, Node 22.12+ and Docker. Build the UI before packaging the executable JAR. The browser assets and API share a single origin.

```sh
(cd console && npm ci && npm run build)
mvn clean verify
python3 -m unittest scripts.test_smoke
java -jar target/relay-1.0.0.jar
```

For hot reload, start the gateway with `PORT=3100` and run `npm run dev` in `console`. Vite proxies `/v1`, `/console` and `/live` to that port.

`mvn test` runs unit tests and Docker-backed integration checks. Testcontainers starts pgvector, Redis and a native Kafka broker. The provider and embedding endpoints are local HTTP fixtures. No paid key is required. Docker-backed tests are skipped if Docker is unavailable. Use `mvn -Dtest=CoreTest,TransportTest test` for the tests that run without Docker.

The [verification suite](.github/workflows/verify.yml) includes **18 Java unit and transport tests, 18 Docker-backed tests and 12 Python verification tests**. Coverage includes HTTP completion while analytics is blocked, eventual log persistence, live route verification, early token delivery, long Unicode frames, terminal frame ordering, chunked input limits, fallback, native provider translation, Redis admission, script cache recovery without duplicate charges, redaction, cache reuse, access control and monitoring.

The [transport tests](src/test/java/dev/relay/TransportTest.java) exercise an upstream stall after the first token, a provider that holds its socket open after `[DONE]`, and a redirect that must never replay a request. The HTTPS test uses the JDK's `keytool` to generate a temporary one-day certificate. It first verifies rejection of the untrusted server and then streams successfully with the test trust store. The test restores the JVM's default TLS context. No external API key is involved.

The multi-stage Docker build compiles the UI and gateway in separate Alpine 3.23 stages. It uses Node 24, Maven 3.9, JDK 25 and BuildKit package caches. The runtime image contains the executable JAR on a Java 25 JRE. In the Cloud environment, temporary build secrets supplied the proxy configuration and certificate trust stores for dependency downloads.

The [clean deployment run](https://github.com/ujjawal-bansal/relay-llm-gateway/actions/runs/52085878606/job/161053881897) extracted the self-hosted ZIP on a fresh runner and started the stock Compose images. Real Ollama generated a response. After stopping and restarting the stack, all three original request IDs remained in PostgreSQL. The next three requests produced a bypass and two hits against the persisted cache. Both starts passed the Prometheus scrape, Grafana data source and ten dashboard panel checks. [Reproduce the deployment check](docs/deployment.md#verify-the-release-on-a-clean-machine).

An earlier local Compose check used native Kafka and bind-mounted Ollama, Prometheus and Grafana binaries to fit a smaller filesystem. It verified login, role-specific controls and logout in Chromium. The combined HTTPS and monitoring configuration passed Compose validation, and Caddy validated its configuration locally.

A follow-up monitoring check used the packaged gateway in demo mode, Prometheus and Grafana on loopback. All ten panel queries ran successfully through Grafana. Both budget panels returned data. The Redis-backed timing measurements below come from live mode with Testcontainers.

### Build a private release

After the console build and `mvn clean verify`, run the following with Python 3.10+. The [packaging script](scripts/package.py) selects project files explicitly, checks the JAR for compiled UI assets and application classes, and writes the source ZIP, self-hosted ZIP, executable and checksums to `target/release/`. The CI workflow uses the same commands.

```sh
python3 scripts/package.py
cd target/release
sha256sum -c relay-SHA256SUMS.txt
```

The bundle excludes `.env`, `.secrets`, runtime data, browser dependencies and Docker volumes. Keep credentials outside application resources. Checksums detect damaged downloads. Authenticate releases separately before distributing them to other people.

## Benchmark

**Relay completed 5,000 simultaneous SSE streams with zero HTTP failures and 3.84 ms p99 request overhead** in a [GitHub Actions run with a 15 ms gate](https://github.com/ujjawal-bansal/relay-llm-gateway/actions/runs/52085645949). The test ran on a four-vCPU Ubuntu runner with Java 25, k6 1.2.3, a local streaming provider fixture, Redis, Kafka and PostgreSQL with pgvector. It measures the warmed gateway on one host. Internet latency, real model inference and provider quotas are outside this test.

| GitHub runner | Median | p95 | p99 | Ordered updates | Completed streams |
| --- | ---: | ---: | ---: | ---: | ---: |
| [First measurement](load/results-5000-actions.txt) | 2.89 ms | 3.84 ms | 4.88 ms | 20,000 | 5,000 |
| [15 ms gate enabled](load/results-5000-actions-gated.txt) | 2.11 ms | 2.91 ms | 3.84 ms | 20,000 | 5,000 |

For each request, k6 measured elapsed time through the end of the HTTP body and subtracted the fixture’s hold time. The resulting overhead includes connection setup, client scheduling, routing and budget checks. The gateway ran in live mode with cache and fallback disabled. After 800 warmups, the gated run opened 74.97 streams/s. The gateway and fixture each reported 5,000 open streams on three checks. The fixture sent 981.6 updates/s across all streams. Every response contained usage and `[DONE]`. PostgreSQL retained 5,800 rows and Redis matched their USD 0.232 synthetic cost.

To repeat the gated run, choose **Actions → Measure 5000 concurrent streams → Run workflow**, select `k6` and `warm-even`, and enable the 15 ms check. The [measurement design](docs/adr/006-stream-measurement.md) covers the fixture, timing boundaries and distinct Node client test. The results are sensitive to host resources and workload. The shared two-vCPU runs below exceeded the same threshold.

### 5,000 simultaneous streams on the shared Cloud host

The following local tests ran with Java 25 on a shared two-vCPU, 8 GiB Linux machine. Use Node 22.12+ with a high file descriptor limit for both Node and Java. Both harnesses start their own Docker dependencies and require no commercial credentials.

With k6 1.2.3 the [connection test](load/held-streams.js) completed **5,000 of 5,000** requests with zero HTTP failures. The gateway and provider both reported 5,000 open streams on three checks. k6 recorded the same peak and verified 20,000 ordered updates, exact token usage and a terminal marker on every stream. See the [raw results](load/results-5000-k6.txt).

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
| [JDK, normal scheduling](load/results-5000-jdk.txt) | 6.44 ms | 13.63 ms | 29.35 ms | 1,453,564 KiB |
| [Apache Classic trial](load/results-5000-classic.txt) | 5.81 ms | 12.78 ms | 30.39 ms | 1,466,864 KiB |
| [JDK, affinity to CPUs 0 and 1](load/results-5000-affinity.txt) | 6.67 ms | 14.03 ms | 42.48 ms | 1,457,016 KiB |

The [HTTP client decision](docs/adr/007-provider-http-client.md) explains why Relay keeps the JDK implementation. CPU affinity also stays at the host default. The machine exposed three logical CPUs with a two-CPU quota. For the affinity trial, `taskset -c 0,1` preceded `mvn` in the k6 command above. This restricted the test JVM, Node and k6. Docker services remained under the original scheduler policy. The extra JVM option for these three runs was `-Xlog:gc,safepoint:file=target/capacity-gc.log:time`.

On Linux, the test reports JVM resident memory when all streams are open and cgroup CPU usage across the measured requests where available. The profiler sampled 18 throttled periods in the normal JDK run and six in the affinity run. Reducing throttling did not produce a lower p99 in this comparison. Each configuration ran once in this series. These measurements cannot establish a single cause for the latency spikes.

### Warmed gateway with the Node client

The gateway now finishes successful HTTP responses before sending analytics and allows Kafka to batch events for 40 ms. The test opens one connection at a time, up to 80 per second, after 800 short warmup requests. It holds 5,000 connections, delivers four numbered updates per connection and releases up to 100 connections per second. Each of the 5,000 responses must include usage and `[DONE]`.

| Warmed run | Updates | Delivery p99 | Before provider p99 | After provider p99 | Overhead p50 | Overhead p95 | Overhead p99 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| [Previous build](load/results-5000-warm.txt) | 20,000 | 4.90 ms | 14.67 ms | 32.96 ms | 8.03 ms | 14.82 ms | 47.46 ms |
| [New build](load/results-5000-completion.txt) | 20,000 | 5.09 ms | 14.06 ms | 10.60 ms | 6.01 ms | 11.46 ms | 29.98 ms |
| [New build, repeat](load/results-5000-reconciled.txt) | 20,000 | 6.01 ms | 25.01 ms | 8.87 ms | 6.70 ms | 13.39 ms | 37.16 ms |

Both new runs used Java 25, ZGC and a 2,500 MB heap cap. They opened 76.85 and 76.30 streams per second and delivered 969.0 and 966.3 updates per second in aggregate. That works out to roughly one update every five seconds for each active stream. The repeat run added connection timing and, after measurement, verified every saved request. PostgreSQL held 5,800 successful rows, including 800 warmups. For the synthetic token counts and configured rates, both the PostgreSQL records and Redis ledger totaled $0.232. No commercial service was called.

The repeat measured 5.37 ms at p99 for client connection setup and 19.34 ms at p99 from the client connecting to the provider reading the request. The first run of the new build measured 0.58 ms at p99 from the completion marker to HTTP response end. The after-provider measurement also includes delivery of the last content event, usage processing and Redis settlement. The request overhead is each client's elapsed time less the fixture's hold time. Individual phase percentiles can come from different requests. The change in results cannot isolate the effects of the new response handling, Kafka batching and run-to-run variation.

```sh
STREAMS=5000 PULSE_ROUNDS=4 WARMUP_STREAMS=800 OPEN_BATCH=1 CLOSE_BATCH=1 \
  mvn -Dtest=CapacityIT -DargLine="-Xmx2500m -XX:TieredStopAtLevel=1 -XX:+UseZGC" test
```

Add `P99_MS=15` to enforce the request overhead target. The [manual GitHub Actions workflow](.github/workflows/stream-capacity.yml) offers a choice of `k6` or `node` clients and `warm-even` or `cold-bursts` schedules and retains the timing report even on a threshold failure.

<details>
<summary>Earlier connection, collector and startup measurements</summary>

### Simultaneous connections

The [capacity test](src/test/java/dev/relay/CapacityIT.java) uses a [Node client and SSE provider](load/concurrent.mjs) on loopback. It opens up to 80 streams per second. After the first token on every connection, it compares the client's open count, the gateway's Prometheus gauge and the provider's pending count. All three must match twice, five seconds apart. It then releases ten streams every 100 ms and checks usage and `[DONE]` on every response. The upstream timeout is 240 seconds for this test.

| Run | Verified active | Completed | Median | p95 | p99 |
| --- | ---: | ---: | ---: | ---: | ---: |
| [Initial run](load/results-5000.txt) | 5,000 | 5,000 | 20.77 ms | 99.61 ms | 634.35 ms |
| [C1 JVM run](load/results-5000-c1.txt) | 5,000 | 5,000 | 21.54 ms | 86.24 ms | 396.09 ms |

Times are per-request wall time minus the measured interval held open by the fixture. They include local TCP, the client, gateway processing, scheduling and JVM warmup. In these two historical runs, the fixture held streams idle between the first delta and release. The second run also included logging and cache changes, so it cannot isolate the effect of compiler settings.

```sh
STREAMS=5000 mvn -Dtest=CapacityIT -DargLine="-Xmx2500m" test
STREAMS=5000 mvn -Dtest=CapacityIT -DargLine="-Xmx2500m -XX:TieredStopAtLevel=1" test
```

### Delivery with 5,000 active streams

With `PULSE_ROUNDS=4`, the fixture sends 20,000 numbered content updates after all streams have opened. It sends ten updates at a time, waits 10 ms between batches, and verifies the active count a third time after every update has arrived. The client checks order on every connection. The provider and client read the same monotonic clock. This is a paced aggregate workload with about five seconds between updates on each individual connection.

| Run | Streams completed | Updates delivered | Updates/s | Delivery p99 | First delta p99 | Request overhead p99 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| [G1](load/results-5000-active.txt) | 5,000 | 20,000 | 971.2 | 6.88 ms | 462.72 ms | 396.03 ms |
| [ZGC](load/results-5000-zgc.txt) | 5,000 | 20,000 | 971.2 | 5.01 ms | 267.91 ms | 188.23 ms |

Delivery time starts at the provider's write and ends when the client sees the complete event. First-delta latency includes connection setup from the client. Request overhead includes request setup and completion, and subtracts the provider's whole hold interval, including the delivery rounds. These intervals can overlap. See the [measurement design](docs/adr/006-stream-measurement.md) for interpretation.

The ZGC run had lower p99 and a slightly higher median request overhead, 23.29 ms versus 20.08 ms. The first 1,000 requests in the ZGC run had 727.98 ms p99 overhead. Later groups of 1,000 ranged from 54.91 to 111.49 ms at p99. Startup contributed to the long tail, and the 15 ms goal remained out of reach throughout the ramp. This is one observation per collector. Repeat the workload on the deployment hardware before selecting JVM flags.

```sh
STREAMS=5000 PULSE_ROUNDS=4 mvn -Dtest=CapacityIT -DargLine="-Xmx2500m -XX:TieredStopAtLevel=1 -Xlog:gc:file=target/g1.log" test
STREAMS=5000 PULSE_ROUNDS=4 mvn -Dtest=CapacityIT -DargLine="-Xmx2500m -XX:TieredStopAtLevel=1 -XX:+UseZGC -Xlog:gc:file=target/zgc.log" test
```

### Cold and warmed schedules on the previous build

The [cold run](load/results-5000-cold.txt) opened eight requests per batch and finished ten at a time. All 5,000 streams completed with usage and a terminal marker. Timed update delivery had a p99 of 5.73 ms. Request overhead was 38.58 ms at p95 and 122.00 ms at p99. The local workflow correctly failed the 15 ms gate. The before-provider and after-provider p99s were 99.77 and 29.83 ms.

In the [warmed run](load/results-5000-warm.txt), 800 short completions preceded 5,000 measured streams. The client opened connections individually at an observed 76.62/s and released them individually at up to 100/s. Three budget admissions and 19 settlements exceeded 15 ms. Admission averaged 1.14 ms and settlement averaged 1.61 ms. These runs changed both warmup and arrival patterns, so they cannot establish the effect of warmup alone.

</details>

### Sustained token delivery with k6

The [k6 script](load/streams.js) drives a [local SSE fixture](src/test/java/dev/relay/BenchmarkIT.java) that flushes 20 deltas 50 ms apart and reports its generation interval in the final content marker. The first three runs predate the Redis script caching change. The fourth used the revised HTTP response handling and Kafka batching. k6 1.2.3 ran a 20-second warmup followed by a 40-second measurement at 32 virtual users. Each request must return HTTP 200, all deltas, usage, a timing marker and a terminal frame. An integration test separately requires the client to acknowledge the first delta before the provider emits its second.

| Run | Completed | HTTP failures | Passed checks | Streams/s | Median | p95 | p99 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| [Earlier](load/results-32vu.txt) | 1,217 | 0 | 3,651 / 3,651 | 29.67 | 20.02 ms | 132.96 ms | 229.38 ms |
| [Previous](load/results-32vu-current.txt) | 1,248 | 0 | 3,744 / 3,744 | 30.68 | 13.06 ms | 56.79 ms | 126.17 ms |
| [Pre-batching](load/results-32vu-latest.txt) | 1,248 | 0 | 3,744 / 3,744 | 30.50 | 12.83 ms | 74.74 ms | 162.77 ms |
| [Current build](load/results-32vu-completion.txt) | 1,258 | 0 | 3,774 / 3,774 | 30.68 | 10.65 ms | 60.66 ms | 104.62 ms |

Overhead is k6 HTTP request duration minus that request's measured fixture generation interval. It includes client, network and scheduling effects. The latest end-to-end p99 was 1.11 seconds. This workload creates and finishes short streams continuously, with 20 timed content writes per second on each active stream. Its p99 is a separate result from the long-lived 5,000-connection test above. A single run per revision on this shared machine cannot establish a speedup. A virtual user can be between requests, so the count is distinct from simultaneously open sockets.

```sh
WARMUP_VUS=32 WARMUP=20s VUS=32 DURATION=40s mvn -Dtest=BenchmarkIT test
```

The following is an unmeasured sustained stress test with 5,000 virtual users for a larger machine with k6 on PATH. It fails when p99 is 15 ms or higher. Verify active streams independently and account for generator saturation before drawing conclusions.

```sh
WARMUP_VUS=250 WARMUP=30s VUS=5000 DURATION=2m P99_MS=15 mvn -Dtest=BenchmarkIT test
```
