# Deploying Relay on a single server

Use a dedicated private host with Docker Compose v2 and OpenSSL. This topology has a single broker, database and ledger. It cannot survive the loss of the host. Arrange encrypted backups and test recovery before relying on it for production traffic.

## Single instance on Render

For a portfolio deployment, create one **Docker Web Service** from the repository root, with the default Dockerfile, one instance and `/healthz` as the health check. The Java process serves the React console at `/` and listens on Render's `PORT`. Keep the local unauthenticated demo off the internet. Relay refuses to start in demo mode on Render.

Use the service's **Environment** page for these settings. Generate three distinct random secrets of at least 32 bytes each, for example by running `openssl rand -hex 32` three times. Never commit them.

| Variable | Value |
| --- | --- |
| `RELAY_MODE` | `standalone` |
| `RELAY_ADMIN_KEY` | First secret. Use it to sign in to the console. |
| `RELAY_JWT_SECRET` | Second secret. Used only by the server. |
| `RELAY_TEAMS` | `[{"name":"Engineering","key":"<team-key>","budget":0.25,"rpm":15}]` with the third secret substituted. Apps use this key at `https://<service>.onrender.com/v1`. |
| `RELAY_SECURE_COOKIES` | `true` |
| `RELAY_DISABLED_PROVIDERS` | `OpenAI,Anthropic,Ollama` for a Groq and Gemini deployment |
| `JAVA_TOOL_OPTIONS` | `-Xmx224m -XX:+UseSerialGC -XX:TieredStopAtLevel=1 -XX:ActiveProcessorCount=2` for a 512 MB instance |

With no configured provider, the authenticated API exposes only `relay-simulator` for zero-cost streaming checks. Set `GROQ_API_KEY`, `GEMINI_API_KEY` or both, then **Save and deploy**. The simulator disappears when a provider is enabled. Check the model list with a team credential at `GET /v1/models`. An optional `RELAY_SHOW_PUBLIC_DEMO=true` links visitors to the separate sample dashboard from the login screen.

Free instances sleep when idle. A restart clears sessions, prompt versions, logs, cache entries and rate and budget counters. The console retains up to 500 requests or four million characters, whichever comes first. Set spending limits at the provider. This mode runs without Kafka, Redis or PostgreSQL and skips semantic caching unless you configure a trusted embedding endpoint. Use the full Compose stack for durable budgets, distributed limits and pgvector.

## Private Ollama bundle

The private Cloud preview is a simulated demo. This separate installation runs real Ollama inference and stores logs, budgets and cache entries on your host. Use a Linux server with Docker Engine, Docker Compose v2 with `--wait` support, Python 3.10+, a POSIX shell, OpenSSL and unzip. Allow room for the runtime images, model downloads and persistent data. The first run needs network access to the image and model registries. You do not need a provider account, JDK, public domain or inbound HTTP ports.

Unpack into a new private directory on the server. Keep the generated configuration and volumes together across restarts.

```sh
umask 077
unzip relay-self-hosted.zip
cd relay
python3 self-host up
```

The launcher uses Compose project `relay-private`. It starts the bundled JAR, PostgreSQL with pgvector, Redis, Kafka, Ollama, Prometheus and Grafana. It downloads missing `smollm2:135m-instruct-q4_K_M` and `all-minilm` weights into the models volume. This small chat model is suitable for checking the integration. Both `up` and `check` use the first team's key for three short synthetic requests. The first bypasses the cache and requires fresh Ollama output, provider-reported usage and the terminal frame. The next two enable caching and must return identical text with a cache hit on the repeat. The launcher prints no credentials. If a cold model load exceeds the embedding timeout, let it finish and run `python3 self-host check`.

| Local address | How to connect |
| --- | --- |
| `http://127.0.0.1:3000` | Use `RELAY_ADMIN_KEY`, `RELAY_OPERATOR_KEY` or `RELAY_VIEWER_KEY` from the server's private `.env`. |
| `http://127.0.0.1:3000/v1` | Use the first `RELAY_TEAMS` entry's `key` for SDK access. Set the model to `smollm2:135m-instruct-q4_K_M`. |
| `http://127.0.0.1:3100` | Grafana's initial username is `admin`. Use `GRAFANA_PASSWORD` from `.env`. |
| `http://127.0.0.1:9090` | Prometheus is available to local users. Keep the host private. |

On a remote host, forward only the ports you need through SSH. Replace `user@server` with your SSH destination.

```sh
ssh -N -L 3000:127.0.0.1:3000 -L 3100:127.0.0.1:3100 user@server
```

Use `python3 self-host validate` to generate credentials and verify the configuration without starting services. You can then edit `RELAY_PORT`, `GRAFANA_PORT` and `PROMETHEUS_PORT` in `.env` before starting. The launcher enforces loopback-only port bindings and the Ollama-only route using [compose.private.yaml](../compose.private.yaml).

```sh
python3 self-host status
python3 self-host check
python3 self-host down
```

The last command removes containers and retains volumes. Restart with `python3 self-host up` in the same directory. Keep the generated `.env` secret and back it up securely. Running from source without the bundled JAR builds from the Dockerfile. If a JAR is already present under `target/`, rebuild it after code changes. For a custom provider catalog, use the manual deployment below in a separate directory and choose unused ports.

## Verify the release on a clean machine

On GitHub, select **Actions → Verify Relay → Run workflow**. The manual run adds a second job on a fresh Linux runner. It downloads the built artifacts, checks their digests, unpacks the self-hosted ZIP and starts the stock Compose services with real local Ollama. The job records the three synthetic request IDs, stops the stack with its volumes intact and starts it again. All six records must be present after the second start. Both cacheable requests must hit the persisted cache. The job also checks the Prometheus scrape target, the Grafana data source and the provisioned dashboard.

This [acceptance check](../scripts/check_private_release.py) is for a clean release test with no other traffic. A normal `push` or pull request runs the standard build and smoke test. The additional manual job downloads container images and local models and needs no commercial API credentials. It shuts down its test stack on exit.

## Manual deployment with custom providers

1. Copy the source tree, excluding local credentials and build caches. Run `./configure` on the destination. It preserves existing credentials and creates missing auth settings when upgrading.
2. Edit `.env` in a private terminal. Add provider credentials, approved model IDs, prices, team keys and budgets. Change `FALLBACK_PROVIDERS` if customer prompts may only leave the network for certain providers. Set `RELAY_LOG_RETENTION_DAYS` explicitly to enable deletion of old request and response records. Keep the console behind a private network.
3. Keep the database and Redis on internal Docker networks. Only SSH and, if enabled, the TLS edge ports need to be reachable. Restrict SSH to trusted clients. Do not publish metrics ports.
4. For the default source build, run `docker compose up -d --build --wait`. If using the prebuilt JAR, copy it to `target/relay-1.0.0.jar` and set `RELAY_DOCKERFILE=Dockerfile.runtime` first. The runtime Dockerfile copies only that JAR. A health check on `/healthz` verifies HTTP liveness. Also perform a real smoke test for dependencies.

## Optional HTTPS inference endpoint

Use this only on a server you control with DNS pointing to it, ports 80 and 443 free, and access to an ACME certificate authority. Set `RELAY_DOMAIN` in `.env` to the plain hostname, e.g. `api.example.com`. This command publishes the inference API and requests a certificate for that hostname.

```sh
docker compose -f compose.yaml -f compose.https.yaml -f compose.monitoring.yaml up -d --build --wait
```

Omit the monitoring file to skip Prometheus and Grafana. For local models add `--profile local` before `up`. Keep the same file list and profiles for subsequent Compose commands. The Caddy configuration flushes streaming frames and returns 404 for the private console, health check and metrics.

Forward the console and Grafana to the operator's machine over an authenticated private connection. For default ports an SSH example is below. Sign into Relay with the appropriate role key. Grafana's initial account is admin with the generated GRAFANA_PASSWORD. Store secrets in a private manager and rotate them on personnel changes.

```sh
ssh -N -L 3000:127.0.0.1:3000 -L 3100:127.0.0.1:3100 user@server
```

Use the forwarded addresses on localhost. If an internal HTTPS proxy exposes the console, set `RELAY_SECURE_COOKIES=true` and trust forwarded headers only behind that proxy.

### Local HTTPS verification

The verification run used Caddy 2.10.2 on loopback, a temporary local certificate authority trusted only by the test client, and the Compose gateway as upstream. The path rules in [Caddyfile](../deploy/Caddyfile) returned 404 for `/`, `/console/config`, `/live`, `/healthz` and `/metrics`. An unauthenticated `/v1/models` returned 401. A team-authenticated request streamed seven Ollama deltas over HTTPS and ended with usage and `[DONE]`. Public DNS, certificate issuance and firewall reachability still need verification on the destination server.

## Verify and operate

- Live startup needs Redis connectivity and permissions for `SCRIPT LOAD`, `EVALSHA`, `EVAL` and the commands used by the scripts. The gateway stops startup if it cannot register the budget scripts. Keep Redis accessible only on the internal network. See the [budget decision record](adr/002-redis-lua.md) for recovery behavior.
- Grafana tracks p99 budget admission and settlement separately. Admission includes the token bucket check when the request bypasses cache lookup. Settlement measures reconciliation of a reservation with the charge. These durations include client pool wait, network and server time. A reservation that already matches the charge needs no Redis write. The histograms include failed attempts and carry no prompt content.
- Use `docker compose ps` and `curl -f http://127.0.0.1:3000/healthz` locally. Check that `init-events` completed successfully. It assigns the new Kafka volume to the unprivileged broker account.
- Use the [route verification commands](usage.md#verify-each-route) with `--require-live` first. Check the provider URLs in the server configuration and confirm the resulting request log. Run the separate cache check with `--cache`. Send only synthetic text. Commercial API calls can incur charges.
- In Grafana, open **Relay • Gateway operations**. Check that the Prometheus target is up and that request counters change. Watch for saturation, growing HTTP failures, latency increases, budget rejections, consumer lag and disk pressure. Back up PostgreSQL and Redis before upgrades.
- Keep the previous executable JAR or image and the corresponding configuration. For a rollback, restore the matching image and settings, then recreate only the gateway. Never delete volumes to roll back application code. Review database compatibility first.
- If switching credentials, rotate the JWT signing key to invalidate existing sessions. Rerun `./configure` after changing METRICS_KEY and recreate Prometheus to refresh its file mount. Grafana uses the generated password only when initializing its own volume.
