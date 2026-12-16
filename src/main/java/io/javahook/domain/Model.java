package io.javahook.domain;

import java.time.Instant;
import java.util.UUID;

/** Domain rows. Plain records; persistence lives in the repositories. */
public final class Model {
    private Model() {}

    public record EndpointRow(
            UUID id, String url, String secret, boolean active,
            Integer rateLimitPerMin, Instant createdAt, Instant updatedAt) {}

    /** payloadJson is the canonical JSON text (Postgres JSONB ::text). */
    public record EventRow(
            UUID id, String type, String payloadJson,
            String idempotencyKey, Instant createdAt) {}

    public record DeliveryRow(
            UUID id, UUID eventId, UUID endpointId, DeliveryStatus status,
            int attemptCount, Instant nextAttemptAt, String lastError,
            Instant createdAt, Instant updatedAt) {}

    public record AttemptRow(
            UUID id, UUID deliveryId, UUID eventId, UUID endpointId,
            int attemptNumber, String status, Integer responseCode,
            String responseExcerpt, String error, long latencyMs, Instant attemptedAt) {}

    public record DlqRow(
            UUID id, UUID deliveryId, UUID eventId, UUID endpointId,
            UUID attemptId, String reason, Instant createdAt, Instant replayedAt) {
        public boolean isOpen() {
            return replayedAt == null;
        }
    }

    /** Everything the worker needs to perform one delivery attempt. */
    public record ClaimedDelivery(
            DeliveryRow delivery, EventRow event, EndpointRow endpoint) {}
}
