# javahook

[![CI](https://github.com/dtsar8/hookrelay-java/actions/workflows/ci.yml/badge.svg)](https://github.com/dtsar8/hookrelay-java/actions/workflows/ci.yml)


> Self-hosted webhook delivery service. One Java jar + Postgres. Retries, DLQ, HMAC signatures, real-time dashboard.

The Java port of the `rusthook` tech spec: the same feature set, reimplemented with the JDK 21
HTTP client, Javalin 6 (embedded Jetty), and plain JDBC — no framework magic, so every moving part
(SQL included) is visible in the code. Target size per spec: ≤ 3000 lines of production code —
the Java production sources are ~2260 lines (tests excluded), the schema is 87 lines of SQL.
The sources are readable in one sitting; migrations are documented separately below.

## Quick start

```bash
docker compose up --build
# app: http://localhost:8080 (dashboard at /, API below, metrics at /metrics)
# if port 8080 is occupied:  APP_PORT=38080 docker compose up --build
```

Postgres 16 and the app are started by that command. `ALLOW_PRIVATE_URLS=true` is set in the
compose file, which permits webhooks to be pointed at a receiver on a local machine or network
during development — **remove it in production** (see Security). With
`host.docker.internal:host-gateway` in the compose file, a receiver running on the host is
reachable from the app container as `http://host.docker.internal:<port>/hook`.

> **Note:** other hookrelay implementations use `ALLOW_PRIVATE_ENDPOINTS=1`; Java uses
> `ALLOW_PRIVATE_URLS=true`. See [impl-quirks.md](https://github.com/dtsar8/hookrelay/blob/main/docs/impl-quirks.md) in the
> meta-repo for a full cross-implementation quirks reference.

Without Docker (needs JDK 21+ and a Postgres):

```bash
./mvnw package -DskipTests
DATABASE_URL=jdbc:postgresql://localhost:5432/javahook \
DATABASE_USER=javahook DATABASE_PASSWORD=javahook \
ALLOW_PRIVATE_URLS=true \
java -jar target/javahook.jar
```

Migrations (`src/main/resources/db/migration/V1__init.sql`) are applied automatically at startup.

## Usage

Endpoint registration (receiver URL + a shared secret):

```bash
curl -X POST localhost:8080/endpoints -H 'Content-Type: application/json' -d '{
  "url": "https://example.com/webhooks",
  "secret": "whsec_shared_secret_example",
  "rate_limit_per_min": 600
}'
# 201 {"id":"...","url":"...","active":true,...}   (the secret is never returned afterwards;
# if "secret" is omitted, a secret is generated and returned exactly once)
```

Event submission. An event is fanned out to `endpoint_id` if given, otherwise to **all active endpoints**:

```bash
curl -X POST localhost:8080/events -H 'Content-Type: application/json' -d '{
  "type": "user.created",
  "payload": {"id": 42, "name": "Ada"},
  "endpoint_id": "<endpoint-uuid>",
  "idempotency_key": "user-42-created-v1"
}'
# 201 {"id":"...","type":"user.created","deduplicated":false,"status":"pending",
#      "deliveries":[{"delivery_id":"...","status":"pending","attempt_count":0,...}]}
```

Re-sending with the same `idempotency_key` (or the same client-supplied `id`) returns
`200` + `"deduplicated":true` + header `Idempotent-Replay: true` and does **not** deliver again.

Follow delivery, inspect the DLQ, replay:

```bash
curl localhost:8080/events/<event-id>                 # event + per-endpoint delivery states
curl localhost:8080/events/<event-id>/attempts        # every HTTP try (code, latency, error)
curl -N -H 'Accept: text/event-stream' localhost:8080/events/<event-id>/attempts   # live SSE
curl localhost:8080/dlq                               # dead-letter queue
curl -X POST localhost:8080/dlq/<dlq-id>/replay       # reset delivery to pending, try again
curl -X DELETE localhost:8080/dlq/<dlq-id>            # purge entry (delivery -> cancelled)
curl localhost:8080/metrics                           # Prometheus exposition
curl localhost:8080/                                  # dashboard (stats, events, DLQ, endpoints)
```

### Verifying signatures at the receiver

Each delivery is a `POST` of the raw payload JSON with these headers:

| Header | Meaning |
|---|---|
| `X-Event-Id`, `X-Event-Type` | event identity |
| `X-Delivery-Id`, `X-Attempt` | delivery id, 1-based attempt number |
| `X-Timestamp` | epoch seconds when the attempt was signed |
| `X-Signature` | `v1=<hex HMAC-SHA256(secret, "<timestamp>.<raw body>")>` |

```python
import hashlib, hmac, time
from http.server import BaseHTTPRequestHandler, HTTPServer

SECRET = b"whsec_your_shared_secret"

class Handler(BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers["Content-Length"]))
        ts = self.headers["X-Timestamp"]
        expected = "v1=" + hmac.new(SECRET, ts.encode() + b"." + body, hashlib.sha256).hexdigest()
        if abs(time.time() - int(ts)) > 300 or not hmac.compare_digest(self.headers["X-Signature"], expected):
            self.send_response(401); self.end_headers(); return
        self.send_response(200); self.end_headers()

HTTPServer(("127.0.0.1", 9000), Handler).serve_forever()
```

Reject stale timestamps (replay window) and compare in constant time, as above.

## Delivery semantics

**State machine** (per event × endpoint pair — a *delivery*):

```
pending → in_flight → delivered
                    ↘ retry_scheduled → in_flight → ...
                    ↘ dlq (terminal, retries exhausted)
dlq --replay--> pending (attempt_count reset to 0; old attempts stay in history)
dlq --purge---> cancelled (terminal)
```

**Retry schedule** (fixed, jittered ±20% to avoid thundering herds):

| Failed attempt | 1 | 2 | 3 | 4 | 5 | 6 | 7 |
|---|---|---|---|---|---|---|---|
| Wait before next | 5s | 5min | 30min | 2h | 5h | 10h | — (DLQ) |

7 attempts total. Override with `RETRY_SCHEDULE_SECONDS=5,300,...` (also used by the tests to
run the whole lifecycle in milliseconds). Only HTTP 2xx counts as delivered; redirects are **not**
followed; timeouts/connect errors/DNS failures count as failed attempts.

**Workers/concurrency.** A scheduler claims due deliveries with
`SELECT ... FOR UPDATE SKIP LOCKED` (in `DeliveryRepository.claimDue`) and a fixed thread pool
(default 10, `WORKER_THREADS`) performs the HTTP calls — Postgres is the queue, no Redis needed,
and running several processes against one DB is safe. Deliveries stranded `in_flight` by a crash
are rescued after `IN_FLIGHT_TIMEOUT_MINUTES` (default 5). Backpressure is bounded by pool size
and claim batch; excess work simply stays `pending` in Postgres.

**Rate limiting** (`rate_limit_per_min` per endpoint, or unlimited): sliding-window, in-memory
(single-binary assumption). Over-limit deliveries are postponed 5s and do **not** consume an attempt.

**DLQ.** After the last attempt the delivery becomes `dlq` and an entry (event payload snapshot,
endpoint, reason, attempt count) appears in `GET /dlq`. *Replay* marks the entry replayed and
resets the delivery to `pending` with `attempt_count = 0` — attempts are appended to the same
delivery history. *Purge* (`DELETE /dlq/{id}`) removes the entry and cancels the delivery.
Open entries also expire automatically: with `DLQ_RETENTION_DAYS=N` (default `0` = disabled) the
worker's poll loop deletes entries older than N days and cancels their deliveries; replayed
entries are retained as history.

## API summary

| Method & path | Purpose |
|---|---|
| `GET /health` | liveness |
| `GET /` | dashboard |
| `GET /stats` | counts by delivery status + DLQ open count |
| `POST /endpoints` | register endpoint (`url`, `secret?`, `active?`, `rate_limit_per_min?`) |
| `GET /endpoints`, `GET /endpoints/{id}` | list/read (secret never exposed) |
| `DELETE /endpoints/{id}` | deactivate endpoint |
| `POST /events` | accept event (`type`, `payload`, `endpoint_id?`/`endpoint_ids?`, `idempotency_key?`, `id?`) |
| `GET /events`, `GET /events/{id}` | list/read (read includes deliveries) |
| `GET /events/{id}/attempts` | JSON attempt history, or SSE stream with `Accept: text/event-stream` |
| `GET /events/{id}/attempts/stream` | SSE stream: `snapshot`, `attempt`, `delivery_status`, `done` events |
| `GET /dlq` (`?include_replayed=true`), `GET /dlq/{id}` | DLQ inspection (includes payload) |
| `POST /dlq/{id}/replay` | replay a DLQ entry |
| `DELETE /dlq/{id}` | purge a DLQ entry |
| `GET /metrics` | Prometheus: `webhook_delivery_total{status}`, `webhook_delivery_duration_seconds` histogram, pending/DLQ gauges |

Errors are JSON: `{"error":"<code>","message":"..."}` with 400/401/404/409/413/422/500 as appropriate.

## Configuration (environment)

| Variable | Default | Meaning |
|---|---|---|
| `PORT` | `8080` | HTTP port (`0` = ephemeral, for tests) |
| `DATABASE_URL` | `jdbc:postgresql://localhost:5432/javahook` | JDBC URL; `postgres://user:pass@host/db` is also accepted and converted |
| `DATABASE_USER` / `DATABASE_PASSWORD` | `javahook` / `javahook` | DB credentials |
| `WORKER_THREADS` | `10` | delivery worker pool size |
| `POLL_INTERVAL_MS` | `1000` | worker claim polling interval |
| `HTTP_TIMEOUT_SECONDS` / `CONNECT_TIMEOUT_SECONDS` | `10` / `5` | per-attempt timeouts |
| `MAX_PAYLOAD_BYTES` | `1048576` | max event payload size (413 beyond) |
| `RETRY_SCHEDULE_SECONDS` | `5,300,1800,7200,18000,36000` | retry backoff schedule |
| `IN_FLIGHT_TIMEOUT_MINUTES` | `5` | rescue stranded in-flight deliveries after this |
| `DLQ_RETENTION_DAYS` | `0` | auto-purge open DLQ entries older than N days (`0` = disabled) |
| `API_KEY` | _(unset)_ | if set, require `Authorization: Bearer <key>` on all API routes except `/`, `/health`, `/metrics` |
| `ALLOW_PRIVATE_URLS` | `false` | **dev only**: allow delivery to loopback/private/reserved IPs |

## Security notes

- **SSRF protection is on by default.** Endpoint URLs must be http/https and must not resolve to
  loopback, RFC-1918 private, link-local (including cloud metadata `169.254.169.254`), CGNAT,
  unique-local IPv6, multicast or other reserved ranges. Checked at registration **and** again at
  every delivery (DNS can change). Residual risk: DNS-rebinding TOCTOU between check and connect;
  pinning resolutions is out of scope for the MVP. `ALLOW_PRIVATE_URLS=true` disables this (local
  dev/tests, and the bundled compose file for convenience).
- **Secrets** are stored in Postgres as provided (needed verbatim for HMAC). Treat the DB as a
  secret store; endpoint secrets are never returned by the API after creation.
- **API key** auth is a single shared `Bearer` token via `API_KEY` (sufficient for a self-hosted
  single-tenant MVP). Multi-tenant keys are a v2 item.
- **Payload size** capped by `MAX_PAYLOAD_BYTES`; response bodies are truncated in attempt records.

## Observability

- Structured-ish logs via SLF4J (`key=value`, one line per delivery outcome).
- Prometheus at `/metrics`: `webhook_delivery_total{status="delivered|failed|dlq"}`,
  `webhook_delivery_duration_seconds` histogram, `webhook_deliveries_pending`,
  `webhook_dlq_entries_open`.
- SSE per-event stream (`snapshot` → `attempt`/`delivery_status` → `done`), implemented as a
  500 ms DB poll per connected client — fine at this scale; the dashboard polls `/stats` instead.

## Architecture

```
┌─────────────────────────────────────────────────┐
│  javahook (single fat jar)                      │
│                                                 │
│  ┌───────────┐   ┌──────────┐   ┌───────────┐  │
│  │  Javalin  │   │  Worker  │   │  SSE /    │  │
│  │  Router   │──▶│  Pool    │──▶│  Metrics  │  │
│  └─────┬─────┘   └────┬─────┘   └───────────┘  │
│        │              │                         │
│        ▼              ▼                         │
│  ┌─────────────────────────────────┐            │
│  │         Postgres (JDBC)         │            │
│  │  events / endpoints / attempts  │            │
│  │  / deliveries / dlq             │            │
│  └─────────────────────────────────┘            │
└─────────────────────────────────────────────────┘
```

| Rust spec component | Java here |
|---|---|
| `tokio` + `axum` | JDK 21 + Javalin 6 (embedded Jetty) |
| `sqlx` | JDBC + HikariCP, hand-written SQL (including `FOR UPDATE SKIP LOCKED`) |
| `reqwest` | `java.net.http.HttpClient` |
| `tracing` | SLF4J simple |
| (spec roadmap) Prometheus/SSE/rate-limiting | implemented (see above) |

Project layout (`src/main/java/io/javahook/`):

```
Main.java            bootstrap + shutdown hook
App.java             HTTP routes, auth filter, JSON mapping, SSE streaming
Config.java          env configuration
ApiException.java    error -> HTTP status mapping
domain/              DeliveryStatus state machine, Model records
db/                  Database (pool/tx), MigrationRunner, repositories, row mappers
worker/              DeliveryWorker (claim loop), HttpDeliverer (HMAC-signed POST),
                     RetryPolicy (schedule+jitter), RateLimiter (per-endpoint window)
security/            HmacSigner, SsrfGuard
metrics/             MetricsRegistry (Prometheus text format)
resources/db/migration/V1__init.sql    schema (~90 lines)
resources/static/index.html            dashboard
```

## Development & tests

```bash
./mvnw test                                                    # unit tests always run
# integration tests use Testcontainers (needs Docker), or point at any Postgres:
JAVAHOOK_TEST_DATABASE_URL=jdbc:postgresql://localhost:5432/javahook_test \
JAVAHOOK_TEST_DATABASE_USER=... JAVAHOOK_TEST_DATABASE_PASSWORD=... \
./mvnw test -Dtest=ApiIntegrationTest
```

- Unit: retry schedule/jitter/terminality, HMAC known-answer vector, SSRF ranges, rate limiter.
- Integration (`ApiIntegrationTest`): real Postgres + real loopback HTTP receiver — delivery with
  signature verification, idempotency dedup, failure→retry→success, exhaustion→DLQ→replay,
  SSE stream, health/metrics smoke. The suite configures a millisecond retry schedule so the
  whole lifecycle runs in seconds. Without Docker and without `JAVAHOOK_TEST_DATABASE_URL` the
  integration class is skipped (aborted), not failed.

## Status vs. the original tech spec

| Feature | Priority in spec | Here |
|---|---|---|
| `POST /events`, `POST /endpoints`, worker, retry, DLQ, HMAC, idempotency | MVP | ✅ |
| SSE `/events/:id/attempts`, per-endpoint rate limiting, `/metrics` | v1.1 | ✅ |
| Real-time dashboard | (tagline) | ✅ minimal dashboard at `/` |
| Multi-tenant API keys | v2 | ❌ (single optional `API_KEY` instead) |
| gRPC streaming API | v2 | ❌ |
| DLQ auto-purge TTL | open question | ✅ `DLQ_RETENTION_DAYS` (opt-in, default off) |

Answers to the spec's open questions, as decided here: workers default **10** (configurable);
queue = Postgres `SKIP LOCKED`, not Redis; retry schedule is **global-configurable**, jitter ±20%,
**7 attempts** total (6 backoff steps); DLQ *replay resets the delivery* (new attempts appended to
its history); auth = optional shared Bearer key; SSRF on by default; SSE pushes on every state
change (DB-polled per client).

## License

MIT
