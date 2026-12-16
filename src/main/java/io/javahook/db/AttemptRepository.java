package io.javahook.db;

import io.javahook.domain.Model;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class AttemptRepository {
    private final Database database;

    public AttemptRepository(Database database) {
        this.database = database;
    }

    public List<Model.AttemptRow> listForEvent(UUID eventId) {
        return database.transact(conn -> {
            List<Model.AttemptRow> out = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT * FROM attempts WHERE event_id = ? ORDER BY attempted_at ASC, attempt_number ASC")) {
                ps.setObject(1, eventId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(RowMappers.attempt(rs));
                }
            }
            return out;
        });
    }

    public List<Model.AttemptRow> listForDelivery(UUID deliveryId) {
        return database.transact(conn -> {
            List<Model.AttemptRow> out = new ArrayList<>();
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT * FROM attempts WHERE delivery_id = ? ORDER BY attempt_number ASC")) {
                ps.setObject(1, deliveryId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(RowMappers.attempt(rs));
                }
            }
            return out;
        });
    }
}
