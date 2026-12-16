-- javahook schema (MVP): events fan out to deliveries (event x endpoint), every HTTP try is an attempt.

CREATE TABLE IF NOT EXISTS endpoints (
    id                   UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    url                  TEXT NOT NULL,
    secret               TEXT NOT NULL,
    active               BOOLEAN NOT NULL DEFAULT TRUE,
    rate_limit_per_min   INTEGER,
    created_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT endpoints_url_len CHECK (char_length(url) BETWEEN 1 AND 2048),
    CONSTRAINT endpoints_secret_len CHECK (char_length(secret) >= 8),
    CONSTRAINT endpoints_rate_limit CHECK (rate_limit_per_min IS NULL OR rate_limit_per_min > 0)
);

CREATE TABLE IF NOT EXISTS events (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    event_type      TEXT NOT NULL,
    payload         JSONB NOT NULL,
    idempotency_key TEXT UNIQUE,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT events_type_len CHECK (char_length(event_type) BETWEEN 1 AND 128)
);

CREATE TABLE IF NOT EXISTS deliveries (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    event_id        UUID NOT NULL REFERENCES events (id) ON DELETE CASCADE,
    endpoint_id     UUID NOT NULL REFERENCES endpoints (id) ON DELETE CASCADE,
    status          TEXT NOT NULL DEFAULT 'pending',
    attempt_count   INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_error      TEXT,
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT deliveries_status_check CHECK (
        status IN ('pending', 'in_flight', 'retry_scheduled', 'delivered', 'dlq', 'cancelled')
    ),
    CONSTRAINT deliveries_attempt_count_check CHECK (attempt_count >= 0),
    CONSTRAINT deliveries_event_endpoint_unique UNIQUE (event_id, endpoint_id)
);

-- Worker claim path: due pending or retry_scheduled rows, oldest first.
CREATE INDEX IF NOT EXISTS deliveries_due_idx
    ON deliveries (next_attempt_at, created_at)
    WHERE status IN ('pending', 'retry_scheduled');

CREATE INDEX IF NOT EXISTS deliveries_event_idx ON deliveries (event_id);
CREATE INDEX IF NOT EXISTS deliveries_in_flight_idx
    ON deliveries (updated_at)
    WHERE status = 'in_flight';

CREATE TABLE IF NOT EXISTS attempts (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    delivery_id      UUID NOT NULL REFERENCES deliveries (id) ON DELETE CASCADE,
    event_id         UUID NOT NULL REFERENCES events (id) ON DELETE CASCADE,
    endpoint_id      UUID NOT NULL REFERENCES endpoints (id) ON DELETE CASCADE,
    attempt_number   INTEGER NOT NULL,
    status           TEXT NOT NULL,
    response_code    INTEGER,
    response_excerpt TEXT,
    error            TEXT,
    latency_ms       BIGINT NOT NULL DEFAULT 0,
    attempted_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT attempts_status_check CHECK (status IN ('success', 'failed')),
    CONSTRAINT attempts_number_check CHECK (attempt_number >= 1)
);

CREATE INDEX IF NOT EXISTS attempts_delivery_idx ON attempts (delivery_id, attempted_at);
CREATE INDEX IF NOT EXISTS attempts_event_idx ON attempts (event_id, attempted_at);

CREATE TABLE IF NOT EXISTS dlq (
    id           UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    delivery_id  UUID NOT NULL REFERENCES deliveries (id) ON DELETE CASCADE,
    event_id     UUID NOT NULL REFERENCES events (id) ON DELETE CASCADE,
    endpoint_id  UUID NOT NULL REFERENCES endpoints (id) ON DELETE CASCADE,
    attempt_id   UUID REFERENCES attempts (id) ON DELETE SET NULL,
    reason       TEXT NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    replayed_at  TIMESTAMPTZ
);

-- At most one open DLQ entry per delivery. Replay marks the row, so a later failure can open a fresh entry.
CREATE UNIQUE INDEX IF NOT EXISTS dlq_open_delivery_idx
    ON dlq (delivery_id)
    WHERE replayed_at IS NULL;

CREATE INDEX IF NOT EXISTS dlq_created_idx ON dlq (created_at DESC) WHERE replayed_at IS NULL;
