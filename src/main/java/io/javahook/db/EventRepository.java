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

public final class EventRepository {
    private final Database database;

    public EventRepository(Database database) {
        this.database = database;
    }

    public record CreateResult(Model.EventRow event, List<Model.DeliveryRow> deliveries, boolean deduplicated) {}

    /**
     * Inserts the event and one delivery per endpoint atomically.
     * If {@code idempotencyKey} (or a client-supplied {@code suppliedId}) already exists,
     * nothing is inserted and the existing event/deliveries are returned with deduplicated=true.
     */
    public CreateResult create(String type, String payloadJson, String idempotencyKey,
                               UUID suppliedId, List<UUID> endpointIds) {
        return database.transact(conn -> {
            if (idempotencyKey != null) {
                Optional<Model.EventRow> existing = findByIdempotencyKey(conn, idempotencyKey);
                if (existing.isPresent()) {
                    return new CreateResult(existing.get(),
                            DeliveryRepository.listForEvent(conn, existing.get().id()), true);
                }
            }
            if (suppliedId != null) {
                Optional<Model.EventRow> existing = findById(conn, suppliedId);
                if (existing.isPresent()) {
                    return new CreateResult(existing.get(),
                            DeliveryRepository.listForEvent(conn, existing.get().id()), true);
                }
            }
            UUID eventId = suppliedId != null ? suppliedId : UUID.randomUUID();
            Model.EventRow event;
            String sql = """
                    INSERT INTO events (id, event_type, payload, idempotency_key)
                    VALUES (?, ?, ?::jsonb, ?)
                    RETURNING id, event_type, payload::text AS payload, idempotency_key, created_at""";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setObject(1, eventId);
                ps.setString(2, type);
                ps.setString(3, payloadJson);
                ps.setString(4, idempotencyKey);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    event = RowMappers.event(rs);
                }
            }
            List<Model.DeliveryRow> deliveries = new ArrayList<>();
            for (UUID endpointId : endpointIds) {
                String dsql = """
                        INSERT INTO deliveries (event_id, endpoint_id)
                        VALUES (?, ?)
                        RETURNING *""";
                try (PreparedStatement ps = conn.prepareStatement(dsql)) {
                    ps.setObject(1, eventId);
                    ps.setObject(2, endpointId);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        deliveries.add(RowMappers.delivery(rs));
                    }
                }
            }
            return new CreateResult(event, deliveries, false);
        });
    }

    public Optional<Model.EventRow> findById(UUID id) {
        return database.transact(conn -> findById(conn, id));
    }

    static Optional<Model.EventRow> findById(Connection conn, UUID id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, event_type, payload::text AS payload, idempotency_key, created_at FROM events WHERE id = ?")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(RowMappers.event(rs)) : Optional.empty();
            }
        }
    }

    static Optional<Model.EventRow> findByIdempotencyKey(Connection conn, String key) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, event_type, payload::text AS payload, idempotency_key, created_at FROM events WHERE idempotency_key = ?")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(RowMappers.event(rs)) : Optional.empty();
            }
        }
    }

    public List<Model.EventRow> listRecent(int limit) {
        return database.transact(conn -> {
            List<Model.EventRow> out = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT id, event_type, payload::text AS payload, idempotency_key, created_at "
                            + "FROM events ORDER BY created_at DESC LIMIT ?")) {
                ps.setInt(1, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(RowMappers.event(rs));
                }
            }
            return out;
        });
    }
}
