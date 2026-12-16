# Implementation plan: from idea to complete code, commit by commit

Goal: verify the algorithm implementation in code at each intermediate stage.
Every commit below compiles (`mvn compile`), and once tests are added — passes (`mvn test` for the relevant classes). Build runs through the Maven Wrapper (`./mvnw`); the local dependency repository can be overridden with `-Dmaven.repo.local=<path>` if needed.

| # | Commit | What is added | Intermediate check |
|---|--------|---------------|--------------------|
| 1 | `docs: project idea and implementation plan` | README (idea), this plan, `.gitignore` | `git status` clean on tracked files; no broken links |
| 2 | `build: Maven project scaffold (pom, wrapper, Main stub)` | `pom.xml`, `mvnw`/`.mvn`, minimal `Main` | `./mvnw -B compile` — BUILD SUCCESS |
| 3 | `core: env configuration and domain model` | `Config`, `ApiException`, `domain/DeliveryStatus`, `domain/Model` | `./mvnw -B compile` |
| 4 | `feat: pure algorithms — retry, HMAC, SSRF, rate limit` | `worker/RetryPolicy`, `worker/RateLimiter`, `security/HmacSigner`, `security/SsrfGuard` | `./mvnw -B test -Dtest='RetryPolicyTest,HmacSignerTest,SsrfGuardTest,RateLimiterTest'` — 11 tests |
| 5 | `feat: DB layer — Hikari, migrations, repositories` | `db/*`, `metrics/MetricsRegistry`, `resources/db/migration/V1__init.sql` | `./mvnw -B test` (unit from step 4) + SQL layer compiles |
| 6 | `feat: delivery engine — HTTP with HMAC and worker pool` | `worker/HttpDeliverer`, `worker/DeliveryWorker` | `./mvnw -B test` (unit) + worker compiles |
| 7 | `feat: HTTP API (endpoints, events, DLQ, SSE, metrics) and real Main` | `App`, final `Main` (migrations → API → worker, shutdown hook) | `./mvnw -B test` (unit) + API compiles |
| 8 | `test: integration test against real Postgres and dashboard` | `ApiIntegrationTest` (Testcontainers or `JAVAHOOK_TEST_DATABASE_URL`), `static/index.html` | `./mvnw -B test` — all 17 tests: signature, dedup, retry, DLQ+replay, SSE, health/metrics |
| 9 | `deploy: Dockerfile and docker-compose (app + Postgres)` | `Dockerfile`, `docker-compose.yml`, `.dockerignore` | `docker compose config -q` + `docker compose up --build` smoke (`/health`, delivery) |
| 10 | `docs: final README (API, config, security, DLQ semantics)` | complete `README.md` | `git status` clean; `./mvnw -B test` green |
| 11 | `docs: anonymized documentation and code comments` | README, this plan, code comments — no personal data or local paths | `grep` for personal markers returns empty; `./mvnw -B test` green |
| 12 | `feat: DLQ auto-purge TTL (DLQ_RETENTION_DAYS)` | `Config.dlqRetentionDays`, `DlqRepository.purgeExpired`, called in worker poll | integration test `dlqEntriesExpireByTtl`; `./mvnw -B test` — 18 tests |

Decisions recorded during implementation (open questions from the spec): 10 workers by default; queue — Postgres `SKIP LOCKED`, no Redis; backoff globally configurable, jitter ±20%, 7 attempts total; replay = reset delivery to `pending` preserving attempt history; auth — optional shared Bearer key; SSRF guard enabled by default.
