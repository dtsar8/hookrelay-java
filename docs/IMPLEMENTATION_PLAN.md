# План реализации: от идеи до полного кода, по коммитам

Цель: тестирование реализации алгоритма кодом на каждом промежуточном этапе.
Каждый коммит ниже — собирающийся (`mvn compile`), а где появляются тесты — зелёный
(`mvn test` релевантных классов). Сборка выполняется через Maven Wrapper (`./mvnw`);
локальный репозиторий зависимостей при необходимости переопределяется параметром
`-Dmaven.repo.local=<path>`.

| # | Коммит | Что добавляется | Промежуточная проверка |
|---|--------|-----------------|------------------------|
| 1 | `docs: идея проекта и план реализации` | README (идея), этот план, `.gitignore` | `git status` чист по трекаемым файлам; ссылок-битых нет |
| 2 | `build: каркас Maven-проекта (pom, wrapper, Main-заглушка)` | `pom.xml`, `mvnw`/`.mvn`, минимальный `Main` | `./mvnw -B compile` — BUILD SUCCESS |
| 3 | `core: конфигурация из env и доменная модель` | `Config`, `ApiException`, `domain/DeliveryStatus`, `domain/Model` | `./mvnw -B compile` |
| 4 | `feat: чистые алгоритмы — retry, HMAC, SSRF, rate limit` | `worker/RetryPolicy`, `worker/RateLimiter`, `security/HmacSigner`, `security/SsrfGuard` | `./mvnw -B test -Dtest='RetryPolicyTest,HmacSignerTest,SsrfGuardTest,RateLimiterTest'` — 11 тестов |
| 5 | `feat: слой БД — Hikari, миграции, репозитории` | `db/*`, `metrics/MetricsRegistry`, `resources/db/migration/V1__init.sql` | `./mvnw -B test` (unit из п.4) + компиляция SQL-слоя |
| 6 | `feat: движок доставки — HTTP с HMAC и воркер-пул` | `worker/HttpDeliverer`, `worker/DeliveryWorker` | `./mvnw -B test` (unit) + компиляция воркера |
| 7 | `feat: HTTP API (endpoints, events, DLQ, SSE, metrics) и реальный Main` | `App`, финальный `Main` (миграции → API → воркер, shutdown hook) | `./mvnw -B test` (unit) + компиляция API |
| 8 | `test: интеграционный тест с реальным Postgres и dashboard` | `ApiIntegrationTest` (Testcontainers или `JAVAHOOK_TEST_DATABASE_URL`), `static/index.html` | `./mvnw -B test` — все 17 тестов: подпись, dedup, retry, DLQ+replay, SSE, health/metrics |
| 9 | `deploy: Dockerfile и docker-compose (app + Postgres)` | `Dockerfile`, `docker-compose.yml`, `.dockerignore` | `docker compose config -q` + `docker compose up --build` smoke (`/health`, доставка) |
| 10 | `docs: финальный README (API, конфиг, безопасность, семантика DLQ)` | полный `README.md` | `git status` чист; `./mvnw -B test` финально зелёный |
| 11 | `docs: обезличенная форма документации и комментариев` | README, этот план, комментарии кода — без персональных данных и локальных путей | `grep` по персональным маркерам пуст; `./mvnw -B test` зелёный |
| 12 | `feat: DLQ auto-purge TTL (DLQ_RETENTION_DAYS)` | `Config.dlqRetentionDays`, `DlqRepository.purgeExpired`, вызов в poll воркера | интеграционный тест `dlqEntriesExpireByTtl`; `./mvnw -B test` — 18 тестов |

Решения, зафиксированные в ходе реализации (открытые вопросы из ТЗ): воркеров по умолчанию 10;
очередь — Postgres `SKIP LOCKED`, без Redis; backoff глобально-конфигурируем,
jitter ±20%, всего 7 попыток; replay = сброс доставки в `pending` с сохранением истории
попыток; auth — опциональный общий Bearer-ключ; SSRF-защита включена по умолчанию.
