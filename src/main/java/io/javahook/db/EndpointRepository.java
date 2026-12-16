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

public final class EndpointRepository {
    private final Database database;

    public EndpointRepository(Database database) {
        this.database = database;
    }

    public Model.EndpointRow insert(String url, String secret, boolean active, Integer rateLimitPerMin) {
        return database.transact(conn -> {
            String sql = """
                    INSERT INTO endpoints (url, secret, active, rate_limit_per_min)
                    VALUES (?, ?, ?, ?)
                    RETURNING *""";
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, url);
                ps.setString(2, secret);
                ps.setBoolean(3, active);
                if (rateLimitPerMin == null) ps.setObject(4, null);
                else ps.setInt(4, rateLimitPerMin);
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    return RowMappers.endpoint(rs);
                }
            }
        });
    }

    public Optional<Model.EndpointRow> findById(UUID id) {
        return database.transact(conn -> findById(conn, id));
    }

    static Optional<Model.EndpointRow> findById(Connection conn, UUID id) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM endpoints WHERE id = ?")) {
            ps.setObject(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(RowMappers.endpoint(rs)) : Optional.empty();
            }
        }
    }

    public List<Model.EndpointRow> list(int limit) {
        return database.transact(conn -> {
            List<Model.EndpointRow> out = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT * FROM endpoints ORDER BY created_at DESC LIMIT ?")) {
                ps.setInt(1, limit);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(RowMappers.endpoint(rs));
                }
            }
            return out;
        });
    }

    public List<Model.EndpointRow> findAllActive() {
        return database.transact(conn -> {
            List<Model.EndpointRow> out = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT * FROM endpoints WHERE active ORDER BY created_at ASC")) {
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(RowMappers.endpoint(rs));
                }
            }
            return out;
        });
    }

    /** Soft delete: deactivate so in-flight schedule stops claiming new work for it. */
    public boolean deactivate(UUID id) {
        return database.transact(conn -> {
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE endpoints SET active = FALSE, updated_at = now() WHERE id = ?")) {
                ps.setObject(1, id);
                return ps.executeUpdate() > 0;
            }
        });
    }
}
