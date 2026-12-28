# Relay · Self-hosted LLM gateway

[![Verify Relay](https://github.com/ujjawal-bansal/relay-llm-gateway/actions/workflows/verify.yml/badge.svg?branch=main)](https://github.com/ujjawal-bansal/relay-llm-gateway/actions/workflows/verify.yml)
![Java 25](https://img.shields.io/badge/Java-25-1D4ED8)
![Spring Boot 4](https://img.shields.io/badge/Spring_Boot-4-287A36)
![React + TypeScript](https://img.shields.io/badge/React-TypeScript-07677D)

[Quick start](#quick-start) · [Integration](#connect-an-app) · [Architecture](#architecture) · [Project structure](#project-structure) · [Benchmark](#benchmark) · [Testing](#build-and-test) · [Guides](#guides)

Relay routes text chat through one OpenAI-compatible endpoint to **Groq, Gemini, Ollama, OpenAI and Anthropic**. Provider credentials stay on the gateway. Each team gets a key, a request limit and a monthly budget.

The React console shows which model answered, how long it took and what it cost. Open a request to inspect the redacted messages, replay them against another model or rate a cached answer.

**[Try the public demo](https://relay-llm-gateway.gardendate256.chatgpt.site)** · Explore sample traffic, replay requests and [simulate a provider failure](https://relay-llm-gateway.gardendate256.chatgpt.site/#playground). The demo runs in your browser with simulated replies. Refresh to reset your session. Use the self-hosted gateway below for real API requests.

![Relay dashboard showing sample traffic, latency and spend](docs/overview.png)

## What Relay handles

| Capability | How it works |
| --- | --- |
| Streaming | Translates provider responses into Server-Sent Events (SSE). Each delta includes token and cost estimates. |
| Fallback | Uses provider health and Resilience4j circuit breakers. A timeout or HTTP 429 can trigger one retry before output begins. |
| Team limits | Redis Lua scripts enforce a shared token bucket and reserve budget before each provider attempt. |
| Semantic cache | Uses Ollama embeddings and pgvector. Checks numbers, units and direction before reusing an answer. |
| PII masking | Replaces detected email addresses, phone numbers, Aadhaar numbers, PANs and card numbers with placeholders. Restoration depends on the model preserving them. |
| Prompt experiments | Splits traffic between two versions of a system prompt and compares cost, latency and user ratings. |

## Quick start

### Try the demo

You only need Git and Docker. The demo uses simulated responses and in-memory history. It resets on restart and makes no provider calls.

```sh
git clone https://github.com/ujjawal-bansal/relay-llm-gateway.git
cd relay-llm-gateway
docker build -t relay .
docker run --rm -p 127.0.0.1:3000:3000 relay
```

Open [the console](http://127.0.0.1:3000). Keep the demo private because it has no login. Its cache compares word frequencies, while live mode uses embeddings.

In a second terminal, send a streaming request. Run it twice to see the response header `X-Relay-Cache` change from `miss` to `hit`.

```sh
curl -iN http://127.0.0.1:3000/v1/chat/completions \
  -H 'Authorization: Bearer demo' \
  -H 'Content-Type: application/json' \
  -H 'X-Relay-Cache: true' \
  -d '{"model":"openai/gpt-oss-20b","stream":true,
       "messages":[{"role":"user","content":"Explain a token bucket."}],
       "stream_options":{"include_usage":true}}'
```

Find the request in **Request logs** and select **Replay in playground**. Change the model, run it again and compare the two entries.

### Use real models

Stop the demo before starting another stack on port 3000.

| Deployment | What you need |
| --- | --- |
| [Single instance on Render](docs/deployment.md#single-instance-on-render) | One Docker web service with console and team keys. Logs and budget counters reset on restart. |
| [Private Ollama](docs/deployment.md#private-ollama-bundle) | The self-hosted bundle and a Linux host. The launcher downloads a CPU model and verifies streaming and cache reuse. |
| [Hosted providers](docs/usage.md#live-deployment-with-docker-compose) | Docker Compose v2 and OpenSSL. Run `./configure`, set a provider key in the server's `.env`, then run `docker compose up -d --build --wait`. |

New Compose configurations disable OpenAI and Anthropic by default. The model ID `openai/gpt-oss-20b` uses **Groq** through `GROQ_API_KEY`. For Gemini, configure `GEMINI_API_KEY`. [Provider setup and billing](docs/usage.md#groq-without-openai-or-anthropic-billing)

## Connect an app

Use the OpenAI Python SDK (`python3 -m pip install openai`). Set these variables in your client shell. For live traffic, replace `demo` with a Relay team key and choose a model from `GET /v1/models`.

```sh
export OPENAI_BASE_URL=http://127.0.0.1:3000/v1
export OPENAI_API_KEY=demo
```

```python
from openai import OpenAI

client = OpenAI()
stream = client.chat.completions.create(
    model="openai/gpt-oss-20b",
    messages=[{"role": "user", "content": "What is a circuit breaker?"}],
    stream=True,
)
for event in stream:
    if event.choices:
        print(event.choices[0].delta.content or "", end="", flush=True)
```

Relay supports one text completion per request. See [API compatibility](docs/usage.md#api-and-behavior) for supported parameters and limits.

| Interface | Purpose |
| --- | --- |
| `GET /v1/models` | Discover the enabled model IDs. |
| `POST /v1/chat/completions` | Request JSON or a stream of SSE frames. |
| `POST /v1/ratings` | Rate a logged completion with `1` or `-1` using its request ID. |
| `X-Relay-Cache: true` | Opt into semantic reuse for up to 24 hours. |
| `X-Relay-Fallback: false` | Keep the request on the selected provider. |

## Architecture

```mermaid
flowchart TD
    App["Application / SDK"] <-->|Chat and SSE| Web["Spring MVC controllers"]
    UI["React console"] <-->|REST and WebSocket| Web
    Web --> Core["Services · Java 25 virtual threads"]
    Core <-->|Stream| AI["LLM providers"]
    Core --> Data["Repositories"]
    Core -.->|Redacted log| Kafka["Kafka"]
    Kafka -.-> Worker["Log ingestion service"]
    Worker --> Data
    Data --> PG[("PostgreSQL + pgvector")]
    Data --> Redis[("Redis + Lua")]
```

### How a live request flows

1. **Authenticate and prepare.** The gateway resolves the team key, selects any requested prompt version and masks detected personal information.
2. **Check limits and cache.** A cache hit consumes a rate token and skips generation. Detected PII or an unavailable embedding service bypasses the cache.
3. **Route and stream.** Relay reserves budget for each attempt and forwards tokens on a Java 25 virtual thread. Once output begins, a provider failure ends the stream without a `[DONE]` marker.
4. **Settle and log.** Relay settles the charge using provider token counts. If counts are missing, it retains the reservation. A Kafka consumer saves the redacted record to PostgreSQL and publishes a WebSocket update.

Read the [architecture decisions](docs/development.md#architecture-decisions) for the tradeoffs behind virtual threads, Redis Lua and asynchronous logging.

## Project structure

Backend package paths below are relative to `src/main/java/dev/relay/`.

| Path | Responsibility |
| --- | --- |
| `controller/` | HTTP endpoints, authentication filter, SSE formatting and WebSocket delivery |
| `service/` | Routing, budgets, privacy, caching, prompt experiments and analytics |
| `repository/` | PostgreSQL queries, pgvector searches, Redis scripts and demo storage |
| `model/` and `config/` | Domain records, provider catalog and runtime settings |
| `console/src/` | React and TypeScript dashboard |
| `src/test/`, `eval/` and `load/` | Automated tests, labeled prompt pairs and load scripts |

Follow a chat request through [GatewayController](src/main/java/dev/relay/controller/GatewayController.java), [ChatService](src/main/java/dev/relay/service/ChatService.java) and [ChatResponse](src/main/java/dev/relay/controller/ChatResponse.java). [LayerTest](src/test/java/dev/relay/LayerTest.java) enforces the package boundaries.

## Benchmark

| Recorded experiment | Result | Scope |
| --- | --- | --- |
| [Concurrent streaming](docs/benchmarks.md) | **5,000 simultaneous streams**, 3.84 ms p99 overhead, zero HTTP failures | Warmed four-vCPU runner, k6 and a local streaming fixture. Excludes real model inference and internet latency. |
| [Cache quality](docs/cache-quality.md) | **66 correct hits, 0 incorrect hits**, 18 missed safe matches | 168 synthetic English prompt pairs at 0.95 similarity. Only the final 32 pairs were held back from tuning. |

The cache test checks whether two prompts can share an answer. Test your own traffic before enabling reuse for sensitive requests. [Reproduce the streaming benchmark](.github/workflows/stream-capacity.yml) or [inspect the recorded run](https://github.com/ujjawal-bansal/relay-llm-gateway/actions/runs/52085645949).

## Build and test

Use JDK 25, Maven 3.9+, Node.js 22.12+, Python 3.10+ and Docker. Run from the repository root.

```sh
(cd console && npm ci && npm run build)
mvn clean verify
python3 -m unittest scripts.test_smoke
```

Testcontainers starts PostgreSQL with pgvector, Redis and Kafka. Local fixtures simulate providers. Without Docker, Maven skips the infrastructure tests.

## Guides

- [API examples, settings and prompt experiments](docs/usage.md)
- [Self-hosting, HTTPS and monitoring](docs/deployment.md)
- [Development and release packaging](docs/development.md)
- [Security, billing and operational limits](docs/development.md#operational-limits)
