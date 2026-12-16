package io.javahook.db;

import io.javahook.domain.DeliveryStatus;
import io.javahook.domain.Model;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public final class DeliveryRepository {
    private final Database database;

    public DeliveryRepository(Database database) {
        this.database = database;
    }

    /**
     * Claims due deliveries for workers. The CTE selects candidates with
     * FOR UPDATE SKIP LOCKED, so any number of worker processes/threads can
     * poll concurrently without delivering the same row twice.
     */
    public List<Model.DeliveryRow> claimDue(int limit) {
        return database.transact(conn -> {
            String sql = """
                    WITH claimed AS (
                        SELECT d.id
                        FROM deliveries d
                        JOIN endpoints e ON e.id = d.endpoint_id
                        WHERE e.active
                          AND d.status IN ('pending', 'retry_scheduled')
                          AND d.next_attempt_at <= now()
                        ORDER BY d.next_attempt_at, d.created_at
                        FOR UPDATE OF d SKIP LOCKED
                        LIMIT ?
                    )
                    UPDATE deliveries d
                    SET status = 'in_flight', updated_at = now()
                    FROM claimed c
                    WHERE d.id = c.id
                    RETURNING d.*""";
            List<Model.DeliveryRow> out = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setInt(1, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(RowMappers.delivery(rs));
                }
            }
            return out;
        });
    }

    /** Rescue deliveries stranded in in_flight by a crashed worker. Returns rows rescued. */
    public int reclaimStuck(Instant cutoff) {
        return database.transact(conn -> {
            String sql = """
                    UPDATE deliveries
                    SET status = 'retry_scheduled', next_attempt_at = now(), updated_at = now()
                    WHERE status = 'in_flight' AND updated_at < ?""";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setTimestamp(1, Timestamp.from(cutoff));
                return ps.executeUpdate();
            }
        });
    }

    public Optional<Model.DeliveryRow> findById(UUID id) {
        return database.transact(conn -> {
            try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM deliveries WHERE id = ?")) {
                ps.setObject(1, id);
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? Optional.of(RowMappers.delivery(rs)) : Optional.empty();
                }
            }
        });
    }

    public List<Model.DeliveryRow> listForEvent(UUID eventId) {
        return database.transact(conn -> listForEvent(conn, eventId));
    }

    static List<Model.DeliveryRow> listForEvent(Connection conn, UUID eventId) throws SQLException {
        List<Model.DeliveryRow> out = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT * FROM deliveries WHERE event_id = ? ORDER BY created_at ASC")) {
            ps.setObject(1, eventId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) out.add(RowMappers.delivery(rs));
            }
        }
        return out;
    }

    /** Postpones a claimed delivery without consuming an attempt (rate limiting). */
    public void postpone(UUID deliveryId, Instant nextAttemptAt) {
        database.transact(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE deliveries SET status = 'retry_scheduled', next_attempt_at = ?, updated_at = now() WHERE id = ?")) {
                ps.setTimestamp(1, Timestamp.from(nextAttemptAt));
                ps.setObject(2, deliveryId);
                ps.executeUpdate();
            }
            return null;
        });
    }

    /** Records a successful attempt and moves the delivery to delivered, atomically. */
    public void recordDelivered(UUID deliveryId, int attemptNumber, int responseCode,
                                  String responseExcerpt, long latencyMs) {
        database.transact(conn -> {
            insertAttempt(conn, deliveryId, attemptNumber, "success", responseCode, responseExcerpt, null, latencyMs);
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE deliveries SET status = 'delivered', attempt_count = ?, last_error = NULL, updated_at = now() WHERE id = ?")) {
                ps.setInt(1, attemptNumber);
                ps.setObject(2, deliveryId);
                ps.executeUpdate();
            }
            return null;
        });
    }

    /**
     * Records a failed attempt. If {@code toDlq} the delivery goes terminal-dlq and an
     * open DLQ entry is created (same transaction); otherwise retry_scheduled at nextAttemptAt.
     */
    public UUID recordFailed(UUID deliveryId, UUID eventId, UUID endpointId, int attemptNumber,
                               Integer responseCode, String responseExcerpt, String error,
                               long latencyMs, boolean toDlq, Instant nextAttemptAt) {
        return database.transact(conn -> {
            UUID attemptId = insertAttempt(conn, deliveryId, attemptNumber, "failed",
                    responseCode, responseExcerpt, error, latencyMs);
            String newStatus = toDlq ? DeliveryStatus.DLQ.dbValue() : DeliveryStatus.RETRY_SCHEDULED.dbValue();
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE deliveries SET status = ?, attempt_count = ?, next_attempt_at = ?, last_error = ?, updated_at = now() WHERE id = ?")) {
                ps.setString(1, newStatus);
                ps.setInt(2, attemptNumber);
                ps.setTimestamp(3, Timestamp.from(toDlq ? Instant.now() : nextAttemptAt));
                ps.setString(4, truncate(error, 2000));
                ps.setObject(5, deliveryId);
                ps.executeUpdate();
            }
            if (toDlq) {
                String reason = "max attempts exceeded: " + (error != null ? error : "http " + responseCode);
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO dlq (delivery_id, event_id, endpoint_id, attempt_id, reason) VALUES (?, ?, ?, ?, ?) "
                                + "ON CONFLICT (delivery_id) WHERE replayed_at IS NULL DO NOTHING")) {
                    ps.setObject(1, deliveryId);
                    ps.setObject(2, eventId);
                    ps.setObject(3, endpointId);
                    ps.setObject(4, attemptId);
                    ps.setString(5, truncate(reason, 2000));
                    ps.executeUpdate();
                }
            }
            return attemptId;
        });
    }

    private UUID insertAttempt(Connection conn, UUID deliveryId, int attemptNumber, String status,
                               Integer responseCode, String excerpt, String error, long latencyMs)
            throws SQLException {
        // event/endpoint are derived from the delivery row inside the same statement.
        String sql = """
                INSERT INTO attempts (delivery_id, event_id, endpoint_id, attempt_number, status,
                                      response_code, response_excerpt, error, latency_ms)
                SELECT d.id, d.event_id, d.endpoint_id, ?, ?, ?, ?, ?, ?
                FROM deliveries d WHERE d.id = ?
                RETURNING id""";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, attemptNumber);
            ps.setString(2, status);
            if (responseCode == null) ps.setObject(3, null);
            else ps.setInt(3, responseCode);
            ps.setString(4, truncate(excerpt, 512));
            ps.setString(5, truncate(error, 2000));
            ps.setLong(6, latencyMs);
            ps.setObject(7, deliveryId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return RowMappers.uuid(rs, "id");
            }
        }
    }

    static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }

    public Map<String, Long> countsByStatus() {
        return database.transact(conn -> {
            Map<String, Long> out = new HashMap<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT status, count(*) AS c FROM deliveries GROUP BY status")) {
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.put(rs.getString("status"), rs.getLong("c"));
                }
            }
            return out;
        });
    }

    public long pendingCount() {
        return database.transact(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT count(*) FROM deliveries WHERE status IN ('pending', 'retry_scheduled', 'in_flight')")) {
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        });
    }
}
