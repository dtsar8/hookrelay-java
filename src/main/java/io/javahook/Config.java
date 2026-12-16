package io.javahook;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** Runtime configuration, sourced from environment variables (see README). */
public record Config(
        int port,
        String databaseUrl,
        String databaseUser,
        String databasePassword,
        int workerThreads,
        long pollIntervalMs,
        Duration httpTimeout,
        Duration connectTimeout,
        long maxPayloadBytes,
        String apiKey,
        boolean allowPrivateUrls,
        List<Duration> retrySchedule,
        Duration inFlightTimeout,
        long dlqRetentionDays) {

    /** Default retry schedule from the tech spec: 5s, 5min, 30min, 2h, 5h, 10h. */
    public static final List<Duration> DEFAULT_RETRY_SCHEDULE = List.of(
            Duration.ofSeconds(5),
            Duration.ofMinutes(5),
            Duration.ofMinutes(30),
            Duration.ofHours(2),
            Duration.ofHours(5),
            Duration.ofHours(10));

    public Config {
        retrySchedule = retrySchedule == null || retrySchedule.isEmpty()
                ? DEFAULT_RETRY_SCHEDULE
                : List.copyOf(retrySchedule);
        if (workerThreads < 1) throw new IllegalArgumentException("workerThreads must be >= 1");
        if (maxPayloadBytes < 1) throw new IllegalArgumentException("maxPayloadBytes must be >= 1");
        if (dlqRetentionDays < 0) throw new IllegalArgumentException("dlqRetentionDays must be >= 0");
    }

    public static Config defaults(String databaseUrl, String user, String password) {
        return new Config(8080, databaseUrl, user, password, 10, 1000,
                Duration.ofSeconds(10), Duration.ofSeconds(5), 1_048_576,
                null, false, DEFAULT_RETRY_SCHEDULE, Duration.ofMinutes(5), 0);
    }

    public static Config fromEnv() {
        String url = env("DATABASE_URL", "jdbc:postgresql://localhost:5432/javahook");
        String user = env("DATABASE_USER", "javahook");
        String password = env("DATABASE_PASSWORD", "javahook");
        // Accept a postgres:// URL (Heroku/Railway style) and convert it to JDBC form.
        if (url.startsWith("postgres://") || url.startsWith("postgresql://")) {
            URI uri = URI.create(url);
            String userInfo = uri.getUserInfo();
            if (userInfo != null) {
                String[] parts = userInfo.split(":", 2);
                user = parts[0];
                if (parts.length > 1) password = parts[1];
            }
            StringBuilder sb = new StringBuilder("jdbc:postgresql://");
            sb.append(uri.getHost() == null ? "localhost" : uri.getHost());
            if (uri.getPort() > 0) sb.append(':').append(uri.getPort());
            sb.append(uri.getPath());
            if (uri.getQuery() != null) sb.append('?').append(uri.getQuery());
            url = sb.toString();
        }
        List<Duration> schedule = parseSchedule(env("RETRY_SCHEDULE_SECONDS", null));
        String apiKey = env("API_KEY", null);
        if (apiKey != null && apiKey.isBlank()) apiKey = null;
        return new Config(
                parseInt(env("PORT", "8080"), "PORT"),
                url, user, password,
                parseInt(env("WORKER_THREADS", "10"), "WORKER_THREADS"),
                parseLong(env("POLL_INTERVAL_MS", "1000"), "POLL_INTERVAL_MS"),
                Duration.ofSeconds(parseLong(env("HTTP_TIMEOUT_SECONDS", "10"), "HTTP_TIMEOUT_SECONDS")),
                Duration.ofSeconds(parseLong(env("CONNECT_TIMEOUT_SECONDS", "5"), "CONNECT_TIMEOUT_SECONDS")),
                parseLong(env("MAX_PAYLOAD_BYTES", "1048576"), "MAX_PAYLOAD_BYTES"),
                apiKey,
                Boolean.parseBoolean(env("ALLOW_PRIVATE_URLS", "false")),
                schedule.isEmpty() ? DEFAULT_RETRY_SCHEDULE : schedule,
                Duration.ofMinutes(parseLong(env("IN_FLIGHT_TIMEOUT_MINUTES", "5"), "IN_FLIGHT_TIMEOUT_MINUTES")),
                parseLong(env("DLQ_RETENTION_DAYS", "0"), "DLQ_RETENTION_DAYS"));
    }

    static List<Duration> parseSchedule(String raw) {
        List<Duration> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) return out;
        for (String part : raw.split(",")) {
            String p = part.trim();
            if (!p.isEmpty()) out.add(Duration.ofSeconds(Long.parseLong(p)));
        }
        return out;
    }

    public Config withPort(int newPort) {
        return new Config(newPort, databaseUrl, databaseUser, databasePassword, workerThreads,
                pollIntervalMs, httpTimeout, connectTimeout, maxPayloadBytes, apiKey,
                allowPrivateUrls, retrySchedule, inFlightTimeout, dlqRetentionDays);
    }

    public Config withAllowPrivateUrls(boolean v) {
        return new Config(port, databaseUrl, databaseUser, databasePassword, workerThreads,
                pollIntervalMs, httpTimeout, connectTimeout, maxPayloadBytes, apiKey,
                v, retrySchedule, inFlightTimeout, dlqRetentionDays);
    }

    public Config withWorkerThreads(int v) {
        return new Config(port, databaseUrl, databaseUser, databasePassword, v,
                pollIntervalMs, httpTimeout, connectTimeout, maxPayloadBytes, apiKey,
                allowPrivateUrls, retrySchedule, inFlightTimeout, dlqRetentionDays);
    }

    public Config withPollIntervalMs(long v) {
        return new Config(port, databaseUrl, databaseUser, databasePassword, workerThreads,
                v, httpTimeout, connectTimeout, maxPayloadBytes, apiKey,
                allowPrivateUrls, retrySchedule, inFlightTimeout, dlqRetentionDays);
    }

    public Config withRetrySchedule(List<Duration> v) {
        return new Config(port, databaseUrl, databaseUser, databasePassword, workerThreads,
                pollIntervalMs, httpTimeout, connectTimeout, maxPayloadBytes, apiKey,
                allowPrivateUrls, v, inFlightTimeout, dlqRetentionDays);
    }

    public Config withDlqRetentionDays(long v) {
        return new Config(port, databaseUrl, databaseUser, databasePassword, workerThreads,
                pollIntervalMs, httpTimeout, connectTimeout, maxPayloadBytes, apiKey,
                allowPrivateUrls, retrySchedule, inFlightTimeout, v);
    }

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }

    private static int parseInt(String raw, String name) {
        try { return Integer.parseInt(raw.trim()); }
        catch (NumberFormatException e) { throw new IllegalArgumentException(name + " must be a number, got: " + raw); }
    }

    private static long parseLong(String raw, String name) {
        try { return Long.parseLong(raw.trim()); }
        catch (NumberFormatException e) { throw new IllegalArgumentException(name + " must be a number, got: " + raw); }
    }
}
