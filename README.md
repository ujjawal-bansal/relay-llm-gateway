# Relay · Self-hosted LLM gateway

[![Verify Relay](https://github.com/ujjawal-bansal/relay-llm-gateway/actions/workflows/verify.yml/badge.svg?branch=main)](https://github.com/ujjawal-bansal/relay-llm-gateway/actions/workflows/verify.yml)
![Java 25](https://img.shields.io/badge/Java-25-1D4ED8)
![Spring Boot 4](https://img.shields.io/badge/Spring_Boot-4-287A36)
![React + TypeScript](https://img.shields.io/badge/React-TypeScript-07677D)

[Live on Render](https://relay-llm-gateway-w3l5.onrender.com) · [Architecture](#architecture) · [Quick start](#quick-start) · [Integration](#connect-an-app) · [Project structure](#project-structure) · [Benchmark](#benchmark) · [Testing](#build-and-test) · [Guides](#guides)

Relay gives applications one OpenAI-compatible API for **Gemini, Groq, Ollama, OpenAI and Anthropic**. Apps send a Relay team key. The gateway keeps provider credentials on the server, enforces team limits and streams the answer back.

| Try Relay | What you can do |
| --- | --- |
| **[Public demo](https://relay-llm-gateway.gardendate256.chatgpt.site/)** · No login | [Simulate a 429](https://relay-llm-gateway.gardendate256.chatgpt.site/#playground), watch fallback and replay sample requests. Everything runs in your browser and resets on refresh. |
| **[Hosted console](https://relay-llm-gateway-w3l5.onrender.com/)** · Console key required | Send a real Gemini request and inspect its latency, token usage and cost. The free Render instance can take a minute to wake up. [Check health](https://relay-llm-gateway-w3l5.onrender.com/healthz). |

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

## Architecture

The diagram shows the **full Docker Compose deployment** in live mode. The [Render deployment](docs/deployment.md#single-instance-on-render) runs the same Spring MVC controllers and services on one instance. It stores logs, sessions, prompts and budget counters in memory, so they reset on restart.

[![Relay architecture with Spring MVC controllers, services, repositories, LLM providers, Kafka, Redis and PostgreSQL with pgvector](docs/architecture.svg)](docs/architecture.svg)

### How a live request flows

1. **Authenticate and mask.** Relay checks the team key, resolves any prompt version and masks detected personal information before calling a provider.
2. **Check limits and cache.** A cache hit consumes a rate token and skips generation. Detected PII or a missing embedding service bypasses the cache.
3. **Route and stream.** Relay reserves budget for each attempt. A virtual thread relays tokens as they arrive. Once streaming starts, Relay keeps the same provider to avoid mixing answers.
4. **Settle and log.** Relay uses provider token counts to settle the charge. If usage is missing, it keeps the reservation. A Kafka consumer saves the redacted request to PostgreSQL and updates the console over WebSocket.

[Architecture decisions](docs/development.md#architecture-decisions) cover virtual threads, Redis Lua, caching, log delivery and the tradeoffs behind these choices.

## Quick start

### Run the local demo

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
  -d '{"model":"gemini-3.5-flash-lite","stream":true,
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

Install the [OpenAI Python SDK](https://github.com/openai/openai-python) with `python3 -m pip install openai`. Existing clients can keep their SDK calls. Set the base URL and team key in your client shell. The values below work with the local demo.

```sh
export OPENAI_BASE_URL=http://127.0.0.1:3000/v1
export OPENAI_API_KEY=demo
```

```python
from openai import OpenAI

client = OpenAI()
stream = client.chat.completions.create(
    model="gemini-3.5-flash-lite",
    messages=[{"role": "user", "content": "What is a circuit breaker?"}],
    stream=True,
)
for event in stream:
    if event.choices:
        print(event.choices[0].delta.content or "", end="", flush=True)
```

For live requests, use your gateway’s `/v1` URL, a Relay team key and an enabled model ID. Relay supports one text completion per request. See [API compatibility](docs/usage.md#api-and-behavior) for supported parameters and limits.

| Interface | Purpose |
| --- | --- |
| `GET /v1/models` | Discover the enabled model IDs. |
| `POST /v1/chat/completions` | Request JSON or a stream of SSE frames. |
| `POST /v1/ratings` | Rate a logged completion with `1` or `-1` using its request ID. |
| `X-Relay-Cache: true` | Opt into semantic reuse for up to 24 hours. |
| `X-Relay-Fallback: false` | Keep the request on the selected provider. |

## Project structure

The Java packages below live under [`src/main/java/dev/relay/`](src/main/java/dev/relay/). Other paths start at the repository root.

| Path | Responsibility |
| --- | --- |
| [`controller/`](src/main/java/dev/relay/controller/) | HTTP endpoints, authentication filter, SSE formatting and WebSocket delivery |
| [`service/`](src/main/java/dev/relay/service/) | Routing, budgets, privacy, caching, prompt experiments and analytics |
| [`repository/`](src/main/java/dev/relay/repository/) | PostgreSQL queries, pgvector searches, Redis scripts and in-memory stores |
| [`model/`](src/main/java/dev/relay/model/) and [`config/`](src/main/java/dev/relay/config/) | Domain records, provider catalog and runtime settings |
| [`console/`](console/) | React and TypeScript dashboard served by Spring Boot |
| [`public-demo/`](public-demo/) | Standalone browser demo with simulated providers and tab-local data |
| [`src/test/`](src/test/), [`eval/`](eval/) and [`load/`](load/) | Automated tests, labeled prompt pairs and load scripts |
| [`deploy/`](deploy/), [`monitoring/`](monitoring/) and [`docs/adr/`](docs/adr/) | HTTPS configuration, Prometheus and Grafana setup, and architecture decisions |

Follow a chat request through [GatewayController](src/main/java/dev/relay/controller/GatewayController.java), [ChatService](src/main/java/dev/relay/service/ChatService.java) and [ChatResponse](src/main/java/dev/relay/controller/ChatResponse.java). [LayerTest](src/test/java/dev/relay/LayerTest.java) enforces the package boundaries.

## Benchmark

| Recorded experiment | Result | Scope |
| --- | --- | --- |
| [Concurrent streaming](docs/benchmarks.md) | **5,000 simultaneous streams**, 3.84 ms p99 overhead, zero HTTP failures | Warmed four-vCPU GitHub runner, k6 and a local streaming fixture. Excludes real inference and internet latency. The free Render instance was outside this test. |
| [Cache quality](docs/cache-quality.md) | **66 correct hits, 0 incorrect hits**, 18 missed safe matches | 168 synthetic English prompt pairs at 0.95 similarity. Only the final 32 pairs were held back from tuning. |

The cache test checks whether two prompts can share an answer. Test your own traffic before enabling reuse for sensitive requests. [Reproduce the streaming benchmark](.github/workflows/stream-capacity.yml) or [inspect the recorded run](https://github.com/ujjawal-bansal/relay-llm-gateway/actions/runs/52085645949).

## Build and test

Use JDK 25, Maven 3.9+, Node.js 22.12+, Python 3.10+ and Docker. Run from the repository root.

```sh
(cd console && npm ci && npm run build)
(cd public-demo && npm ci && npm test && npm run build)
mvn clean verify
python3 -m unittest scripts.test_smoke
```

Testcontainers starts PostgreSQL with pgvector, Redis and Kafka. Without Docker, Maven skips those integration tests. The [verification workflow](.github/workflows/verify.yml) uses local provider fixtures. The optional [live provider check](.github/workflows/providers.yml) sends one potentially billable request per selected provider.

## Guides

- [API examples, settings and prompt experiments](docs/usage.md)
- [Self-hosting, HTTPS and monitoring](docs/deployment.md)
- [Development and release packaging](docs/development.md)
- [Security, billing and operational limits](docs/development.md#operational-limits)
