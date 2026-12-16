package io.javahook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.javahook.db.Database;
import io.javahook.db.MigrationRunner;
import io.javahook.security.HmacSigner;
import org.junit.jupiter.api.*;
import org.testcontainers.containers.PostgreSQLContainer;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end: real Postgres (Testcontainers, or JAVAHOOK_TEST_DATABASE_URL when set),
 * real HTTP receiver on loopback, real worker pool.
 */
class ApiIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SECRET = "test-secret-123";

    private static PostgreSQLContainer<?> container;

    private static Database database;
    private static App app;
    private static String baseUrl;
    private static HttpServer receiver;
    private static String receiverUrl;
    private static final HttpClient client = HttpClient.newHttpClient();

    record Captured(String eventId, String signature, String timestamp, String eventType, String body) {}
    private static final List<Captured> captured = new CopyOnWriteArrayList<>();
    private static final Queue<Integer> statusQueue = new ConcurrentLinkedQueue<>();
    private static volatile int fallbackStatus = 200;

    @BeforeAll
    static void startAll() throws Exception {
        String jdbcUrl;
        String user = "javahook";
        String password = "javahook";
        String envUrl = System.getenv("JAVAHOOK_TEST_DATABASE_URL");
        if (envUrl != null) {
            jdbcUrl = envUrl;
            user = envOr("JAVAHOOK_TEST_DATABASE_USER", user);
            password = envOr("JAVAHOOK_TEST_DATABASE_PASSWORD", password);
        } else {
            container = new PostgreSQLContainer<>("postgres:16-alpine")
                    .withDatabaseName("javahook")
                    .withUsername("javahook")
                    .withPassword("javahook");
            try {
                container.start();
            } catch (RuntimeException | LinkageError e) {
                // No Docker available (and no env DB supplied): skip rather than fail.
                Assumptions.abort("Postgres unavailable (set JAVAHOOK_TEST_DATABASE_URL or run Docker): " + e);
                return;
            }
            jdbcUrl = container.getJdbcUrl();
            user = container.getUsername();
            password = container.getPassword();
        }

        // Fast retry schedule for tests: 2 steps -> 3 attempts max (prod default is the spec schedule).
        Config config = Config.defaults(jdbcUrl, user, password)
                .withPort(0)
                .withAllowPrivateUrls(true)
                .withPollIntervalMs(100)
                .withRetrySchedule(List.of(Duration.ofMillis(150), Duration.ofMillis(300)))
                .withDlqRetentionDays(1);
        database = new Database(config);
        new MigrationRunner(database).migrate();
        app = new App(config, database);
        app.start();
        baseUrl = "http://127.0.0.1:" + app.port();

        receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext("/hook", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            captured.add(new Captured(
                    exchange.getRequestHeaders().getFirst("X-Event-Id"),
                    exchange.getRequestHeaders().getFirst("X-Signature"),
                    exchange.getRequestHeaders().getFirst("X-Timestamp"),
                    exchange.getRequestHeaders().getFirst("X-Event-Type"),
                    new String(body, StandardCharsets.UTF_8)));
            Integer queued = statusQueue.poll();
            int status = queued != null ? queued : fallbackStatus;
            byte[] response = (status >= 200 && status < 300 ? "ok" : "receiver error")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        receiver.start();
        receiverUrl = "http://127.0.0.1:" + receiver.getAddress().getPort() + "/hook";
    }

    @AfterAll
    static void stopAll() {
        if (receiver != null) receiver.stop(0);
        if (app != null) app.close();
        if (database != null) database.close();
        if (container != null) container.stop();
    }

    @BeforeEach
    void resetReceiver() {
        captured.clear();
        statusQueue.clear();
        fallbackStatus = 200;
    }

    // ------------------------------------------------------------- tests

    @Test
    void healthAndMetrics() throws Exception {
        JsonNode health = getJson("/health");
        assertEquals("ok", health.get("status").asText());
        String metrics = client.send(HttpRequest.newBuilder(URI.create(baseUrl + "/metrics")).build(),
                HttpResponse.BodyHandlers.ofString()).body();
        assertTrue(metrics.contains("webhook_delivery_total"), metrics);
        assertTrue(metrics.contains("webhook_dlq_entries_open"), metrics);
    }

    @Test
    void deliversWithValidSignature() throws Exception {
        String endpointId = createEndpoint();
        JsonNode created = postJson("/events",
                "{\"type\":\"user.created\",\"payload\":{\"id\":1},\"endpoint_id\":\"" + endpointId + "\"}");
        assertEquals(201, lastStatus);
        String eventId = created.get("id").asText();

        waitFor("delivery", () -> {
            try {
                JsonNode event = getJson("/events/" + eventId);
                return "delivered".equals(event.get("deliveries").get(0).get("status").asText());
            } catch (Exception e) {
                return false;
            }
        });

        List<Captured> mine = capturedFor(eventId);
        assertEquals(1, mine.size());
        Captured c = mine.get(0);
        assertEquals("user.created", c.eventType());
        assertNotNull(c.signature());
        assertTrue(c.signature().startsWith("v1="));
        long ts = Long.parseLong(c.timestamp());
        assertTrue(HmacSigner.verify(SECRET, ts, c.body().getBytes(StandardCharsets.UTF_8),
                c.signature().substring(3)), "HMAC verification failed for " + c.body());

        JsonNode attempts = getJson("/events/" + eventId + "/attempts");
        assertEquals(1, attempts.size());
        assertEquals("success", attempts.get(0).get("status").asText());
        assertEquals(200, attempts.get(0).get("response_code").asInt());
    }

    @Test
    void idempotencyKeyDeduplicates() throws Exception {
        String endpointId = createEndpoint();
        String body = "{\"type\":\"order.paid\",\"payload\":{\"n\":7},\"endpoint_id\":\"" + endpointId
                + "\",\"idempotency_key\":\"order-7-" + UUID.randomUUID() + "\"}";
        JsonNode first = postJson("/events", body);
        assertEquals(201, lastStatus);
        assertFalse(first.get("deduplicated").asBoolean());
        String eventId = first.get("id").asText();

        waitFor("delivered", () -> deliveryStatus(eventId).equals("delivered"));

        JsonNode second = postJson("/events", body);
        assertEquals(200, lastStatus);
        assertTrue(second.get("deduplicated").asBoolean());
        assertEquals(eventId, second.get("id").asText());

        Thread.sleep(400); // allowance for any erroneous second delivery
        assertEquals(1, capturedFor(eventId).size(), "duplicate event must not be delivered twice");
    }

    @Test
    void retriesThenSucceeds() throws Exception {
        String endpointId = createEndpoint();
        statusQueue.add(500); // first attempt fails, the retry (150ms schedule) succeeds
        JsonNode created = postJson("/events",
                "{\"type\":\"flaky\",\"payload\":{\"x\":1},\"endpoint_id\":\"" + endpointId + "\"}");
        String eventId = created.get("id").asText();

        waitFor("delivered after retry", () -> deliveryStatus(eventId).equals("delivered"));
        JsonNode attempts = getJson("/events/" + eventId + "/attempts");
        assertEquals(2, attempts.size());
        assertEquals("failed", attempts.get(0).get("status").asText());
        assertEquals("success", attempts.get(1).get("status").asText());
    }

    @Test
    void dlqAfterExhaustionAndReplay() throws Exception {
        String endpointId = createEndpoint();
        fallbackStatus = 500; // every attempt fails -> 3 attempts (test schedule) -> DLQ
        JsonNode created = postJson("/events",
                "{\"type\":\"always.down\",\"payload\":{\"x\":2},\"endpoint_id\":\"" + endpointId + "\"}");
        String eventId = created.get("id").asText();

        waitFor("dlq entry", () -> {
            try {
                JsonNode dlq = getJson("/dlq?limit=100");
                for (JsonNode e : dlq) if (eventId.equals(e.get("event_id").asText())) return true;
                return false;
            } catch (Exception e) {
                return false;
            }
        });
        assertEquals("dlq", deliveryStatus(eventId));
        assertEquals(3, getJson("/events/" + eventId + "/attempts").size());

        JsonNode dlq = getJson("/dlq?limit=100");
        String dlqId = null;
        for (JsonNode e : dlq) if (eventId.equals(e.get("event_id").asText())) dlqId = e.get("id").asText();
        assertNotNull(dlqId);

        fallbackStatus = 200; // receiver recovers
        JsonNode replayed = postJson("/dlq/" + dlqId + "/replay", "{}");
        assertEquals(200, lastStatus);
        assertEquals("pending", replayed.get("status").asText());

        waitFor("delivered after replay", () -> deliveryStatus(eventId).equals("delivered"));
        // 3 failed attempts + 1 successful replay attempt.
        assertEquals(4, getJson("/events/" + eventId + "/attempts").size());
    }

    @Test
    void dlqEntriesExpireByTtl() throws Exception {
        String endpointId = createEndpoint();
        fallbackStatus = 500;
        JsonNode created = postJson("/events",
                "{\"type\":\"ttl.demo\",\"payload\":{\"x\":3},\"endpoint_id\":\"" + endpointId + "\"}");
        String eventId = created.get("id").asText();

        waitFor("dlq entry present", () -> dlqEntryFor(eventId) != null);
        assertEquals("dlq", deliveryStatus(eventId));

        // Age the entry artificially; the worker's TTL purge (retention = 1 day in tests)
        // must remove it and cancel the delivery without any manual DELETE.
        database.transact(conn -> {
            try (var ps = conn.prepareStatement(
                    "UPDATE dlq SET created_at = now() - interval '3 days' WHERE event_id = ?")) {
                ps.setObject(1, UUID.fromString(eventId));
                ps.executeUpdate();
            }
            return null;
        });

        waitFor("dlq entry purged by ttl", () -> dlqEntryFor(eventId) == null);
        assertEquals("cancelled", deliveryStatus(eventId));
    }

    private String dlqEntryFor(String eventId) {
        try {
            JsonNode dlq = getJson("/dlq?limit=100");
            for (JsonNode e : dlq) if (eventId.equals(e.get("event_id").asText())) return e.get("id").asText();
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    @Test
    void sseStreamEmitsAttempts() {
        assertTimeoutPreemptively(Duration.ofSeconds(15), () -> {
            String endpointId = createEndpoint();
            JsonNode created = postJson("/events",
                    "{\"type\":\"sse.demo\",\"payload\":{\"s\":1},\"endpoint_id\":\"" + endpointId + "\"}");
            String eventId = created.get("id").asText();
            waitFor("delivered", () -> deliveryStatus(eventId).equals("delivered"));

            HttpRequest req = HttpRequest.newBuilder(
                            URI.create(baseUrl + "/events/" + eventId + "/attempts/stream"))
                    .header("Accept", "text/event-stream")
                    .timeout(Duration.ofSeconds(10))
                    .build();
            boolean sawAttemptData = client.send(req, HttpResponse.BodyHandlers.ofLines())
                    .body()
                    .anyMatch(line -> line.contains("\"attempts\"") || line.contains("\"status\""));
            assertTrue(sawAttemptData);
        });
    }

    // ------------------------------------------------------------- helpers

    private volatile int lastStatus;

    private String createEndpoint() throws Exception {
        JsonNode created = postJson("/endpoints",
                "{\"url\":\"" + receiverUrl + "\",\"secret\":\"" + SECRET + "\"}");
        assertEquals(201, lastStatus, created.toString());
        assertNull(created.get("secret"), "secret must not be echoed back");
        return created.get("id").asText();
    }

    private JsonNode postJson(String path, String json) throws Exception {
        HttpResponse<String> resp = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + path))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        lastStatus = resp.statusCode();
        return JSON.readTree(resp.body());
    }

    private JsonNode getJson(String path) throws Exception {
        HttpResponse<String> resp = client.send(
                HttpRequest.newBuilder(URI.create(baseUrl + path)).build(),
                HttpResponse.BodyHandlers.ofString());
        lastStatus = resp.statusCode();
        return JSON.readTree(resp.body());
    }

    private String deliveryStatus(String eventId) {
        try {
            JsonNode event = getJson("/events/" + eventId);
            return event.get("deliveries").get(0).get("status").asText();
        } catch (Exception e) {
            return "unknown";
        }
    }

    private List<Captured> capturedFor(String eventId) {
        List<Captured> out = new ArrayList<>();
        for (Captured c : captured) if (eventId.equals(c.eventId())) out.add(c);
        return out;
    }

    private void waitFor(String description, BooleanSupplier condition) {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        Throwable lastError = null;
        while (System.nanoTime() < deadline) {
            try {
                if (condition.getAsBoolean()) return;
            } catch (Exception e) {
                lastError = e;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        fail("timed out waiting for: " + description + (lastError != null ? " (" + lastError + ")" : ""));
    }

    private static String envOr(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }
}
