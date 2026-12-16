# javahook — идея проекта

> Self-hosted webhook delivery service. One Java jar + Postgres. Retries, DLQ, HMAC signatures, real-time dashboard.

Java-порт техзадания `rusthook` (Webhook Delivery Service на Rust): тот же набор функций,
переписанный на JDK 21 + Javalin 6 + JDBC. Цель по объёму из ТЗ: ≤ 3000 строк продакшн-кода,
≤ 200 строк SQL.

## Идея в одном абзаце

Сервис принимает события (`POST /events`) и зарегистрированные webhook-адреса
(`POST /endpoints`), асинхронно доставляет события HTTP-POST'ом с HMAC-подписью,
повторяет неудачные доставки с экспоненциальным backoff и jitter, а после исчерпания
попыток складывает их в DLQ, откуда можно посмотреть и сделать replay. Postgres —
и очередь (claim через `FOR UPDATE SKIP LOCKED`), и хранилище; Redis не нужен.

## MVP-функции (из ТЗ)

1. `POST /events`, `POST /endpoints`
2. Async delivery worker (`java.net.http.HttpClient`, подписи HMAC-SHA256)
3. Retry: 5s → 5min → 30min → 2h → 5h → 10h (+jitter), потом DLQ
4. DLQ: `GET /dlq`, `POST /dlq/:id/replay`
5. Идемпотентность по `event_id` / `idempotency_key`

## Как реализован этот репозиторий

Реализация идёт поэтапно — от идеи и каркаса до полного кода. Каждый этап — отдельный
коммит, и на каждом этапе код собирается, а релевантные тесты запускаются (см.
[`docs/IMPLEMENTATION_PLAN.md`](docs/IMPLEMENTATION_PLAN.md) — план коммитов и промежуточных тестов).
Финальное описание API/конфигурации появится в README на последнем этапе.
