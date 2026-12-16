package io.javahook.db;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.javahook.Config;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

/** Thin wrapper over a Hikari pool plus a transaction helper. */
public final class Database implements AutoCloseable {
    private final HikariDataSource dataSource;

    public Database(Config config) {
        HikariConfig hikari = new HikariConfig();
        hikari.setJdbcUrl(config.databaseUrl());
        hikari.setUsername(config.databaseUser());
        hikari.setPassword(config.databasePassword());
        hikari.setMaximumPoolSize(Math.max(10, config.workerThreads() + 5));
        hikari.setPoolName("javahook");
        this.dataSource = new HikariDataSource(hikari);
    }

    public DataSource dataSource() {
        return dataSource;
    }

    public Connection connection() throws SQLException {
        return dataSource.getConnection();
    }

    @FunctionalInterface
    public interface TxWork<T> {
        T run(Connection connection) throws SQLException;
    }

    /** Runs work in a transaction: commit on success, rollback on any exception. */
    public <T> T transact(TxWork<T> work) {
        try (Connection c = dataSource.getConnection()) {
            boolean previous = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                T result = work.run(c);
                c.commit();
                return result;
            } catch (Exception e) {
                c.rollback();
                if (e instanceof SQLException sql) throw sql;
                throw new SQLException("transaction failed", e);
            } finally {
                c.setAutoCommit(previous);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("database transaction failed", e);
        }
    }

    @Override
    public void close() {
        dataSource.close();
    }
}
