package io.javahook.db;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Applies classpath SQL migrations (src/main/resources/db/migration/V*.sql)
 * exactly once, tracked in schema_migrations. Intentionally tiny: statements
 * are split on ';' after stripping full-line comments, which is sufficient
 * for the hand-written DDL kept in this project.
 */
public final class MigrationRunner {
    private static final List<String> MIGRATIONS = List.of("V1__init.sql");

    private final Database database;

    public MigrationRunner(Database database) {
        this.database = database;
    }

    public void migrate() {
        database.transact(conn -> {
            try (Statement st = conn.createStatement()) {
                st.execute("""
                        CREATE TABLE IF NOT EXISTS schema_migrations (
                            version TEXT PRIMARY KEY,
                            applied_at TIMESTAMPTZ NOT NULL DEFAULT now()
                        )""");
            }
            for (String name : MIGRATIONS) {
                if (isApplied(conn, name)) continue;
                String sql = readResource("/db/migration/" + name);
                for (String statement : splitStatements(sql)) {
                    try (Statement st = conn.createStatement()) {
                        st.execute(statement);
                    }
                }
                try (PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO schema_migrations (version) VALUES (?)")) {
                    ps.setString(1, name);
                    ps.executeUpdate();
                }
            }
            return null;
        });
    }

    private boolean isApplied(Connection conn, String version) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM schema_migrations WHERE version = ?")) {
            ps.setString(1, version);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private String readResource(String path) {
        try (InputStream in = MigrationRunner.class.getResourceAsStream(path)) {
            if (in == null) throw new IllegalStateException("migration not found on classpath: " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("failed to read migration " + path, e);
        }
    }

    static List<String> splitStatements(String sql) {
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String line : sql.split("\n")) {
            String trimmed = line.strip();
            if (trimmed.startsWith("--")) continue;
            current.append(line).append('\n');
            if (trimmed.endsWith(";")) {
                String stmt = current.toString().strip();
                stmt = stmt.substring(0, stmt.length() - 1).strip();
                if (!stmt.isEmpty()) statements.add(stmt);
                current.setLength(0);
            }
        }
        String tail = current.toString().strip();
        if (!tail.isEmpty()) statements.add(tail);
        return statements;
    }
}
