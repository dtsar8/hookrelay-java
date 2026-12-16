package io.javahook.db;

import io.javahook.domain.DeliveryStatus;
import io.javahook.domain.Model;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;

final class RowMappers {
    private RowMappers() {}

    static UUID uuid(ResultSet rs, String column) throws SQLException {
        String v = rs.getString(column);
        return v == null ? null : UUID.fromString(v);
    }

    static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime v = rs.getObject(column, OffsetDateTime.class);
        return v == null ? null : v.toInstant();
    }

    static Model.EndpointRow endpoint(ResultSet rs) throws SQLException {
        return new Model.EndpointRow(
                uuid(rs, "id"),
                rs.getString("url"),
                rs.getString("secret"),
                rs.getBoolean("active"),
                rs.getObject("rate_limit_per_min", Integer.class),
                instant(rs, "created_at"),
                instant(rs, "updated_at"));
    }

    static Model.EventRow event(ResultSet rs) throws SQLException {
        return new Model.EventRow(
                uuid(rs, "id"),
                rs.getString("event_type"),
                rs.getString("payload"),
                rs.getString("idempotency_key"),
                instant(rs, "created_at"));
    }

    static Model.DeliveryRow delivery(ResultSet rs) throws SQLException {
        return new Model.DeliveryRow(
                uuid(rs, "id"),
                uuid(rs, "event_id"),
                uuid(rs, "endpoint_id"),
                DeliveryStatus.fromDb(rs.getString("status")),
                rs.getInt("attempt_count"),
                instant(rs, "next_attempt_at"),
                rs.getString("last_error"),
                instant(rs, "created_at"),
                instant(rs, "updated_at"));
    }

    static Model.AttemptRow attempt(ResultSet rs) throws SQLException {
        int code = rs.getInt("response_code");
        boolean codeWasNull = rs.wasNull();
        return new Model.AttemptRow(
                uuid(rs, "id"),
                uuid(rs, "delivery_id"),
                uuid(rs, "event_id"),
                uuid(rs, "endpoint_id"),
                rs.getInt("attempt_number"),
                rs.getString("status"),
                codeWasNull ? null : code,
                rs.getString("response_excerpt"),
                rs.getString("error"),
                rs.getLong("latency_ms"),
                instant(rs, "attempted_at"));
    }

    static Model.DlqRow dlq(ResultSet rs) throws SQLException {
        return new Model.DlqRow(
                uuid(rs, "id"),
                uuid(rs, "delivery_id"),
                uuid(rs, "event_id"),
                uuid(rs, "endpoint_id"),
                uuid(rs, "attempt_id"),
                rs.getString("reason"),
                instant(rs, "created_at"),
                instant(rs, "replayed_at"));
    }
}
