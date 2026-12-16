package io.javahook.db;

import io.javahook.domain.Model;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public final class DlqRepository {
    private final Database database;

    public DlqRepository(Database database) {
        this.database = database;
    }

    /** DLQ entry enriched with event/endpoint context for the API and dashboard. */
    public record DlqView(Model.DlqRow entry, String eventType, String payloadJson,
                          String endpointUrl, int attemptCount) {}

    private static final String VIEW_SELECT = """
            SELECT d.*, ev.event_type, ev.payload::text AS payload, ep.url AS endpoint_url, dv.attempt_count
            FROM dlq d
            JOIN events ev ON ev.id = d.event_id
            JOIN endpoints ep ON ep.id = d.endpoint_id
            JOIN deliveries dv ON dv.id = d.delivery_id
            """;

    public List<DlqView> list(boolean includeReplayed, int limit) {
        return database.transact(conn -> {
            List<DlqView> out = new ArrayList<>();
            String where = includeReplayed ? "" : "WHERE d.replayed_at IS NULL ";
            try (PreparedStatement ps = conn.prepareStatement(
                    VIEW_SELECT + where + "ORDER BY d.created_at DESC LIMIT ?")) {
                ps.setInt(1, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(toView(rs));
                }
            }
            return out;
        });
    }

    public Optional<DlqView> findById(UUID id) {
        return database.transact(conn -> findView(conn, id));
    }

    private Optional<DlqView> findView(Connection conn, UUID id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(VIEW_SELECT + "WHERE d.id = ?")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(toView(rs)) : Optional.empty();
            }
        }
    }

    private DlqView toView(ResultSet rs) throws SQLException {
        return new DlqView(RowMappers.dlq(rs), rs.getString("event_type"),
                rs.getString("payload"), rs.getString("endpoint_url"), rs.getInt("attempt_count"));
    }

    /**
     * Replay semantics: the DLQ entry is marked replayed and the delivery is reset to
     * pending with attempt_count=0, so it is delivered again from scratch (new attempts
     * are appended to the same delivery; the old attempts stay in history).
     * Returns false if the entry was already replayed.
     */
    public boolean replay(UUID dlqId) {
        return database.transact(conn -> {
            Optional<Model.DlqRow> found;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT * FROM dlq WHERE id = ? FOR UPDATE")) {
                ps.setObject(1, dlqId);
                try (ResultSet rs = ps.executeQuery()) {
                    found = rs.next() ? Optional.of(RowMappers.dlq(rs)) : Optional.empty();
                }
            }
            if (found.isEmpty()) return false;
            Model.DlqRow entry = found.get();
            if (!entry.isOpen()) return false;
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE dlq SET replayed_at = now() WHERE id = ?")) {
                ps.setObject(1, dlqId);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE deliveries SET status = 'pending', attempt_count = 0, next_attempt_at = now(), "
                            + "last_error = NULL, updated_at = now() WHERE id = ?")) {
                ps.setObject(1, entry.deliveryId());
                ps.executeUpdate();
            }
            return true;
        });
    }

    /** Purge: deletes the DLQ entry and cancels its delivery (terminal). */
    public boolean purge(UUID dlqId) {
        return database.transact(conn -> {
            UUID deliveryId;
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT delivery_id FROM dlq WHERE id = ? FOR UPDATE")) {
                ps.setObject(1, dlqId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return false;
                    deliveryId = RowMappers.uuid(rs, "delivery_id");
                }
            }
            try (PreparedStatement ps = conn.prepareStatement("DELETE FROM dlq WHERE id = ?")) {
                ps.setObject(1, dlqId);
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE deliveries SET status = 'cancelled', updated_at = now() WHERE id = ?")) {
                ps.setObject(1, deliveryId);
                ps.executeUpdate();
            }
            return true;
        });
    }

    /**
     * TTL purge: deletes open DLQ entries created before {@code cutoff} and cancels
     * their deliveries. Replayed entries are retained as history. Returns purged count.
     */
    public int purgeExpired(java.time.Instant cutoff) {
        return database.transact(conn -> {
            java.util.List<UUID> entryIds = new java.util.ArrayList<>();
            java.util.List<UUID> deliveryIds = new java.util.ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, delivery_id FROM dlq WHERE replayed_at IS NULL AND created_at < ? LIMIT 1000")) {
                ps.setTimestamp(1, java.sql.Timestamp.from(cutoff));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        entryIds.add(RowMappers.uuid(rs, "id"));
                        deliveryIds.add(RowMappers.uuid(rs, "delivery_id"));
                    }
                }
            }
            if (entryIds.isEmpty()) return 0;
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM dlq WHERE id = ANY(?)")) {
                ps.setObject(1, entryIds.toArray(new UUID[0]));
                ps.executeUpdate();
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE deliveries SET status = 'cancelled', updated_at = now() WHERE id = ANY(?)")) {
                ps.setObject(1, deliveryIds.toArray(new UUID[0]));
                ps.executeUpdate();
            }
            return entryIds.size();
        });
    }

    public long openCount() {
        return database.transact(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT count(*) FROM dlq WHERE replayed_at IS NULL")) {
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return rs.getLong(1);
                }
            }
        });
    }
}
