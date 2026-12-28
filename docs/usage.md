# Using Relay

[Connect an app](#connect-an-application) · [Hosted providers](#live-deployment-with-docker-compose) · [Route checks](#verify-each-route) · [Settings](#settings) · [API](#api-and-behavior)

## Private self-hosting with Ollama

The `relay-self-hosted.zip` release includes the executable JAR, Compose services, source and a private deployment launcher. On a Linux machine with Docker Compose v2, Python 3.10+, OpenSSL and a POSIX shell, extract the archive and run the following from its `relay` directory.

```sh
python3 self-host up
```

This starts real local inference with a small CPU model, downloads missing model weights and checks uncached streaming with provider-reported usage before verifying cache reuse. The console is at **http://127.0.0.1:3000**. Sign in with the locally generated `RELAY_ADMIN_KEY` in `.env`. Grafana and Prometheus bind to loopback on ports 3100 and 9090. The private configuration disables commercial provider routes. Keep the directory private and retain `.env` for subsequent starts. Read the [private deployment instructions](deployment.md#private-ollama-bundle) for remote access, requirements and shutdown.

## Try it without credentials

The standalone executable JAR needs Java 25. Use the Docker commands below from a source checkout. The demo uses in-memory state, generated history, simulated completions and a local word-vector cache. It makes no provider calls and has no console password. Keep it private and use synthetic input.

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

For a credentialed CI check, use [Check live providers](../.github/workflows/providers.yml) from **Actions → Run workflow** on `main`. Store `GROQ_API_KEY` or `GEMINI_API_KEY` under GitHub Actions repository secrets. Choose **Groq**, **Gemini** or **available** to check both when configured. The workflow has no references to OpenAI or Anthropic secrets. GitHub secrets apply only to CI. A self-hosted server needs its own private configuration.

Only a manual run of this workflow sends hosted requests. It uses one synthetic question per configured route, a 512-token output cap, no fallback or cache, and a fresh team with a USD 0.05 gateway budget per run. The summary reports token counts and catalog cost, omitting generated text. Use provider billing controls for account-wide limits. Rerunning the workflow can incur new charges.

Export a team key as `RELAY_KEY` in a private shell. The [smoke test](../scripts/smoke.py) disables fallback, checks the actual model, parses SSE and requires content, token usage and a terminal frame. With `--cache` it repeats the call and requires an identical cached answer. Use configured model IDs only. Calling commercial models may incur charges.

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
| `RELAY_MODE` | `demo` by default for local use. Compose uses `live`. [Standalone](deployment.md#single-instance-on-render) requires credentials and keeps data in memory. |
| `RELAY_ADMIN_KEY`, `RELAY_OPERATOR_KEY`, `RELAY_VIEWER_KEY` | Distinct console credentials generated by `./configure`. |
| `RELAY_JWT_SECRET`, `RELAY_SECURE_COOKIES` | JWT signing key and optional forced Secure cookie flag for HTTPS. |
| `METRICS_KEY`, `GRAFANA_PASSWORD` | Scrape credential and initial Grafana admin password. |
| `RELAY_LOG_RETENTION_DAYS` | Days of PostgreSQL request history to retain. Zero, the default, disables automatic deletion. Shorter history also shortens analytics windows. |
| `RELAY_TEAMS` | JSON array of unique team names and secret keys. Each budget is monthly USD and each rpm value is a per-minute refill rate and burst capacity. |
| `INR_PER_USD` | Fixed INR display conversion, initially 85. Update to your accounting rate. |
| `RELAY_MODELS` | Optional JSON price catalog with model ID, provider, input and output USD per million tokens. See [defaults](../src/main/java/dev/relay/config/Settings.java). Verify rates and model availability before use. |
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
