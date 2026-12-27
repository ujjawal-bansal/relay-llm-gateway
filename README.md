# Relay · Self-hosted LLM gateway

[![Verify Relay](https://github.com/ujjawal-bansal/relay-llm-gateway/actions/workflows/verify.yml/badge.svg?branch=main)](https://github.com/ujjawal-bansal/relay-llm-gateway/actions/workflows/verify.yml)
![Java 25](https://img.shields.io/badge/Java-25-1D4ED8)
![Spring Boot 4](https://img.shields.io/badge/Spring_Boot-4-287A36)
![React + TypeScript](https://img.shields.io/badge/React-TypeScript-07677D)

[Quick start](#quick-start) · [Architecture](#architecture) · [Project structure](#project-structure) · [Benchmark](#benchmark) · [Guides](#guides)

Route text chat to **Groq, Gemini, Ollama, OpenAI or Anthropic** through one OpenAI-compatible endpoint. Keep provider keys on the server and give each team its own key, rate limit and monthly budget.

Relay streams tokens, tracks cost and can retry another provider before the first token. The React console shows live logs, p50/p99 latency and cache savings. Replay requests, compare prompt versions and review cached answers.

![Relay dashboard with sample traffic](docs/overview.png)

## Quick start

From the repository root, run the private demo with Docker. It uses simulated replies and in-memory data. No provider key is required.

```sh
docker build -t relay .
docker run --rm -p 127.0.0.1:3000:3000 relay
```

Open [the console](http://localhost:3000) and try **Playground**. To connect an existing OpenAI SDK app, set its base URL and use a Relay team key. The demo accepts `demo`.

```sh
export OPENAI_BASE_URL=http://localhost:3000/v1
export OPENAI_API_KEY=demo
```

For real replies, use [private Ollama](docs/deployment.md#private-ollama-bundle) or [configure a hosted provider](docs/usage.md#live-deployment-with-docker-compose). Keep the unauthenticated demo private.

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

In live mode, Relay masks detected PII and checks rate limits. An eligible cache hit skips generation. Otherwise, Relay reserves budget before each provider attempt. The ingestion service saves logs before publishing live updates to the console.

## Project structure

| Path | Responsibility |
| --- | --- |
| `src/main/java/dev/relay/controller/` | HTTP endpoints, authentication filter, SSE and WebSocket delivery |
| `…/service/` | Routing, redaction, caching, billing, prompt experiments and analytics |
| `…/repository/` | SQL, vector lookups, Redis scripts and in-memory demo storage |
| `…/model/` and `…/config/` | Domain records and runtime settings |
| `console/src/` | React and TypeScript dashboard |
| `src/test/`, `eval/` and `load/` | Java tests, cache evaluation and load scripts |

[LayerTest](src/test/java/dev/relay/LayerTest.java) checks that controllers go through services and persistence stays in repositories.

## Benchmark

A [recorded k6 run](https://github.com/ujjawal-bansal/relay-llm-gateway/actions/runs/52085645949) completed **5,000 simultaneous SSE streams** with **3.84 ms p99 overhead** and zero HTTP failures on a warmed four-vCPU runner. The test used a local provider fixture. [Method, results and reproduction steps](docs/benchmarks.md).

## Guides

[API and examples](docs/usage.md) · [Self-hosting](docs/deployment.md) · [Build and test](docs/development.md) · [Architecture decisions](docs/development.md#architecture-decisions) · [Cache evaluation](docs/cache-quality.md) · [Operational limits](docs/development.md#operational-limits)
