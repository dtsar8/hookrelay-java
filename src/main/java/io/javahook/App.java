package io.javahook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javahook.db.*;
import io.javahook.domain.DeliveryStatus;
import io.javahook.domain.Model;
import io.javahook.metrics.MetricsRegistry;
import io.javahook.security.SsrfGuard;
import io.javahook.worker.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;

/**
 * HTTP API wiring. Routes:
 * <pre>
 * POST /endpoints                      register webhook URL + secret
 * GET  /endpoints, /endpoints/{id}     list/read (secret never returned)
 * DELETE /endpoints/{id}               deactivate
 * POST /events                         accept event, fan out to endpoint(s)
 * GET  /events, /events/{id}           read event + deliveries
 * GET  /events/{id}/attempts           JSON attempts; SSE stream with Accept: text/event-stream
 * GET  /events/{id}/attempts/stream    SSE stream (explicit)
 * GET  /dlq, GET /dlq/{id}             dead-letter queue inspection
 * POST /dlq/{id}/replay                reset delivery to pending (attempt_count = 0)
 * DELETE /dlq/{id}                     purge entry, cancel delivery
 * GET  /metrics                        Prometheus exposition
 * GET  /stats, /health, /              dashboard
 * </pre>
 */
public final class App implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(App.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Config config;
    private final EndpointRepository endpoints;
    private final EventRepository events;
    private final DeliveryRepository deliveries;
    private final AttemptRepository attempts;
    private final DlqRepository dlq;
    private final MetricsRegistry metrics = new MetricsRegistry();
    private final DeliveryWorker worker;
    private final String dashboardHtml;
    private Javalin javalin;

    public App(Config config, Database database) {
        this.config = config;
        this.endpoints = new EndpointRepository(database);
        this.events = new EventRepository(database);
        this.deliveries = new DeliveryRepository(database);
        this.attempts = new AttemptRepository(database);
        this.dlq = new DlqRepository(database);
        this.worker = new DeliveryWorker(config, events, endpoints, deliveries, dlq,
                new HttpDeliverer(config), new RetryPolicy(config.retrySchedule()),
                new RateLimiter(), metrics);
        this.dashboardHtml = loadDashboard();
    }

    public void start() {
        javalin = Javalin.create();
        registerRoutes(javalin);
        javalin.start(config.port());
        worker.start();
        log.info("javahook listening on port {} (db={}, allowPrivateUrls={}, apiKey={})",
                javalin.port(), config.databaseUrl(), config.allowPrivateUrls(),
                config.apiKey() != null ? "required" : "disabled");
    }

    public int port() {
        if (javalin == null) throw new IllegalStateException("app not started");
        return javalin.port();
    }

    @Override
    public void close() {
        worker.close();
        if (javalin != null) javalin.stop();
    }

    // ------------------------------------------------------------------ routes

    private void registerRoutes(Javalin app) {
        app.before(ctx -> {
            String path = ctx.path();
            if (config.apiKey() == null) return;
            if (path.equals("/") || path.equals("/health") || path.equals("/metrics")) return;
            String auth = ctx.header("Authorization");
            String expected = "Bearer " + config.apiKey();
            boolean ok = auth != null && MessageDigest.isEqual(
                    auth.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8));
            if (!ok) throw new ApiException(401, "unauthorized", "missing or invalid API key");
        });

        app.exception(ApiException.class, (e, ctx) -> json(ctx, e.status(), errorJson(e.code(), e.getMessage())));
        app.exception(Exception.class, (e, ctx) -> {
            log.error("unhandled error on {} {}", ctx.method(), ctx.path(), e);
            json(ctx, 500, errorJson("internal_error", "internal server error"));
        });

        app.get("/health", ctx -> json(ctx, 200, object("status", "ok", "service", "javahook")));
        app.get("/", ctx -> ctx.contentType("text/html; charset=utf-8").result(dashboardHtml));
        app.get("/stats", ctx -> stats(ctx));
        app.get("/metrics", ctx -> ctx.contentType("text/plain; version=0.0.4; charset=utf-8")
                .result(metrics.renderPrometheus(safePending(), safeDlqOpen())));

        app.post("/endpoints", this::createEndpoint);
        app.get("/endpoints", ctx -> {
            ArrayNode arr = JSON.createArrayNode();
            for (Model.EndpointRow e : endpoints.list(limitParam(ctx, 100))) arr.add(endpointJson(e, null));
            json(ctx, 200, arr);
        });
        app.get("/endpoints/{id}", ctx -> {
            Model.EndpointRow e = endpoints.findById(parseUuid(ctx, "id"))
                    .orElseThrow(() -> ApiException.notFound("endpoint"));
            json(ctx, 200, endpointJson(e, null));
        });
        app.delete("/endpoints/{id}", ctx -> {
            if (!endpoints.deactivate(parseUuid(ctx, "id"))) throw ApiException.notFound("endpoint");
            ctx.status(204);
        });

        app.post("/events", this::createEvent);
        app.get("/events", ctx -> {
            ArrayNode arr = JSON.createArrayNode();
            for (Model.EventRow e : events.listRecent(limitParam(ctx, 50))) arr.add(eventSummaryJson(e));
            json(ctx, 200, arr);
        });
        app.get("/events/{id}", ctx -> {
            UUID id = parseUuid(ctx, "id");
            Model.EventRow e = events.findById(id).orElseThrow(() -> ApiException.notFound("event"));
            ObjectNode out = eventWithDeliveriesJson(e, deliveries.listForEvent(id));
            json(ctx, 200, out);
        });
        app.get("/events/{id}/attempts", ctx -> {
            UUID id = parseUuid(ctx, "id");
            if (events.findById(id).isEmpty()) throw ApiException.notFound("event");
            String accept = ctx.header("Accept");
            if (accept != null && accept.contains("text/event-stream")) {
                streamAttempts(ctx, id);
            } else {
                ArrayNode arr = JSON.createArrayNode();
                for (Model.AttemptRow a : attempts.listForEvent(id)) arr.add(attemptJson(a));
                json(ctx, 200, arr);
            }
        });
        app.get("/events/{id}/attempts/stream", ctx -> {
            UUID id = parseUuid(ctx, "id");
            if (events.findById(id).isEmpty()) throw ApiException.notFound("event");
            streamAttempts(ctx, id);
        });

        app.get("/dlq", ctx -> {
            boolean includeReplayed = "true".equalsIgnoreCase(ctx.queryParam("include_replayed"));
            ArrayNode arr = JSON.createArrayNode();
            for (DlqRepository.DlqView v : dlq.list(includeReplayed, limitParam(ctx, 100))) arr.add(dlqJson(v));
            json(ctx, 200, arr);
        });
        app.get("/dlq/{id}", ctx -> {
            DlqRepository.DlqView v = dlq.findById(parseUuid(ctx, "id"))
                    .orElseThrow(() -> ApiException.notFound("dlq entry"));
            json(ctx, 200, dlqJson(v));
        });
        app.post("/dlq/{id}/replay", ctx -> {
            UUID id = parseUuid(ctx, "id");
            DlqRepository.DlqView v = dlq.findById(id).orElseThrow(() -> ApiException.notFound("dlq entry"));
            if (!v.entry().isOpen()) throw new ApiException(409, "conflict", "dlq entry already replayed");
            if (!dlq.replay(id)) throw new ApiException(409, "conflict", "dlq entry already replayed");
            ObjectNode out = object("id", id.toString());
            out.put("delivery_id", v.entry().deliveryId().toString());
            out.put("event_id", v.entry().eventId().toString());
            out.put("status", "pending");
            out.put("replayed", true);
            json(ctx, 200, out);
        });
        app.delete("/dlq/{id}", ctx -> {
            if (!dlq.purge(parseUuid(ctx, "id"))) throw ApiException.notFound("dlq entry");
            ctx.status(204);
        });
    }

    // ------------------------------------------------------------------ handlers

    private void createEndpoint(Context ctx) {
        JsonNode body = readJsonBody(ctx);
        String url = textField(body, "url");
        if (url == null || url.isBlank()) throw ApiException.badRequest("url is required");
        SsrfGuard.assertUrlAllowed(url, config.allowPrivateUrls());

        String secret = textField(body, "secret");
        boolean generated = false;
        if (secret == null || secret.isBlank()) {
            secret = generateSecret();
            generated = true;
        }
        if (secret.length() < 8) throw ApiException.badRequest("secret must be at least 8 characters");

        boolean active = body.has("active") ? body.get("active").asBoolean(true) : true;
        Integer rateLimit = null;
        if (body.hasNonNull("rate_limit_per_min")) {
            rateLimit = body.get("rate_limit_per_min").asInt(0);
            if (rateLimit <= 0) throw ApiException.badRequest("rate_limit_per_min must be > 0");
        } else if (body.hasNonNull("rateLimitPerMin")) {
            rateLimit = body.get("rateLimitPerMin").asInt(0);
            if (rateLimit <= 0) throw ApiException.badRequest("rate_limit_per_min must be > 0");
        }

        Model.EndpointRow created = endpoints.insert(url.trim(), secret, active, rateLimit);
        ctx.header("Location", "/endpoints/" + created.id());
        json(ctx, 201, endpointJson(created, generated ? secret : null));
    }

    private void createEvent(Context ctx) {
        JsonNode body = readJsonBody(ctx);
        String type = firstText(body, "type", "event_type");
        if (type == null || type.isBlank()) throw ApiException.badRequest("type is required");
        if (type.length() > 128) throw ApiException.badRequest("type must be at most 128 characters");

        JsonNode payload = body.has("payload") ? body.get("payload")
                : body.has("data") ? body.get("data") : null;
        if (payload == null || payload.isNull()) throw ApiException.badRequest("payload is required");
        String payloadJson = payload.toString();
        if (payloadJson.getBytes(StandardCharsets.UTF_8).length > config.maxPayloadBytes()) {
            throw new ApiException(413, "payload_too_large",
                    "payload exceeds MAX_PAYLOAD_BYTES=" + config.maxPayloadBytes());
        }

        String idempotencyKey = firstText(body, "idempotency_key", "idempotencyKey");
        UUID suppliedId = null;
        String rawId = firstText(body, "id", "event_id");
        if (rawId != null && !rawId.isBlank()) {
            try {
                suppliedId = UUID.fromString(rawId.trim());
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest("id must be a UUID");
            }
        }

        List<UUID> endpointIds = resolveEndpointIds(body);
        EventRepository.CreateResult result = events.create(type.trim(), payloadJson, idempotencyKey, suppliedId, endpointIds);

        if (result.deduplicated()) ctx.header("Idempotent-Replay", "true");
        ObjectNode out = object("id", result.event().id().toString())
                .put("event_id", result.event().id().toString())
                .put("type", result.event().type());
        out.set("payload", parsePayload(result.event().payloadJson()));
        if (result.event().idempotencyKey() != null) out.put("idempotency_key", result.event().idempotencyKey());
        out.put("deduplicated", result.deduplicated());
        out.put("status", overallStatus(result.deliveries()));
        ArrayNode arr = JSON.createArrayNode();
        for (Model.DeliveryRow d : result.deliveries()) arr.add(deliveryJson(d));
        out.set("deliveries", arr);
        json(ctx, result.deduplicated() ? 200 : 201, out);
    }

    private String overallStatus(List<Model.DeliveryRow> eventDeliveries) {
        if (eventDeliveries.isEmpty()) return "accepted_no_deliveries";
        if (eventDeliveries.stream().allMatch(d -> d.status() == DeliveryStatus.DELIVERED)) return "delivered";
        if (eventDeliveries.stream().anyMatch(d -> d.status() == DeliveryStatus.DLQ)) return "dlq";
        return "pending";
    }

    private List<UUID> resolveEndpointIds(JsonNode body) {
        LinkedHashSet<UUID> ids = new LinkedHashSet<>();
        String single = firstText(body, "endpoint_id", "endpointId");
        if (single != null && !single.isBlank()) ids.add(parseUuidValue(single, "endpoint_id"));
        JsonNode many = body.has("endpoint_ids") ? body.get("endpoint_ids") : body.get("endpointIds");
        if (many != null && many.isArray()) {
            for (JsonNode n : many) ids.add(parseUuidValue(n.asText(), "endpoint_ids"));
        }
        if (!ids.isEmpty()) {
            List<UUID> validated = new ArrayList<>();
            for (UUID id : ids) {
                Model.EndpointRow e = endpoints.findById(id)
                        .orElseThrow(() -> ApiException.unprocessable("unknown endpoint_id: " + id));
                if (!e.active()) throw ApiException.unprocessable("endpoint is inactive: " + id);
                validated.add(id);
            }
            return validated;
        }
        List<UUID> activeIds = new ArrayList<>();
        for (Model.EndpointRow e : endpoints.findAllActive()) activeIds.add(e.id());
        return activeIds;
    }

    private void stats(Context ctx) {
        Map<String, Long> counts = deliveries.countsByStatus();
        ObjectNode byStatus = JSON.createObjectNode();
        for (DeliveryStatus s : DeliveryStatus.values()) {
            byStatus.put(s.dbValue(), counts.getOrDefault(s.dbValue(), 0L));
        }
        ObjectNode out = object("deliveries_by_status", byStatus);
        out.put("dlq_open", safeDlqOpen());
        out.put("pending", safePending());
        json(ctx, 200, out);
    }

    // ------------------------------------------------------------------ SSE

    private void streamAttempts(Context ctx, UUID eventId) {
        ctx.status(200);
        ctx.contentType("text/event-stream; charset=utf-8");
        ctx.header("Cache-Control", "no-cache");
        ctx.header("Connection", "keep-alive");
        ctx.header("X-Accel-Buffering", "no");

        OutputStream out;
        try {
            out = ctx.res().getOutputStream();
        } catch (IOException e) {
            log.debug("SSE stream could not be opened for event {}: {}", eventId, e.toString());
            return;
        }
        PrintWriter writer = new PrintWriter(out, true, StandardCharsets.UTF_8);

        int sentAttempts = 0;
        String lastStatusSignature = "";
        long deadline = System.nanoTime() + java.time.Duration.ofMinutes(30).toNanos();
        boolean first = true;
        int idleRounds = 0;
        try {
            while (System.nanoTime() < deadline) {
                List<Model.AttemptRow> current = attempts.listForEvent(eventId);
                List<Model.DeliveryRow> currentDeliveries = deliveries.listForEvent(eventId);

                if (first) {
                    ObjectNode snapshot = JSON.createObjectNode();
                    ArrayNode arr = JSON.createArrayNode();
                    for (Model.AttemptRow a : current) arr.add(attemptJson(a));
                    snapshot.set("attempts", arr);
                    ArrayNode darr = JSON.createArrayNode();
                    for (Model.DeliveryRow d : currentDeliveries) darr.add(deliveryJson(d));
                    snapshot.set("deliveries", darr);
                    sendEvent(writer, "snapshot", snapshot.toString());
                    sentAttempts = current.size();
                    first = false;
                } else {
                    while (sentAttempts < current.size()) {
                        sendEvent(writer, "attempt", attemptJson(current.get(sentAttempts)).toString());
                        sentAttempts++;
                    }
                }

                String signature = currentDeliveries.toString();
                if (!signature.equals(lastStatusSignature)) {
                    lastStatusSignature = signature;
                    ArrayNode darr = JSON.createArrayNode();
                    for (Model.DeliveryRow d : currentDeliveries) darr.add(deliveryJson(d));
                    sendEvent(writer, "delivery_status", darr.toString());
                }

                boolean allTerminal = !currentDeliveries.isEmpty()
                        && currentDeliveries.stream().allMatch(d -> d.status().isTerminal());
                if (allTerminal && sentAttempts >= current.size()) {
                    sendEvent(writer, "done", "{\"event_id\":\"" + eventId + "\"}");
                    break;
                }

                if (writer.checkError()) break;
                idleRounds++;
                if (idleRounds % 20 == 0) writer.print(": heartbeat\n\n");
                writer.flush();
                Thread.sleep(500);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void sendEvent(PrintWriter writer, String event, String data) {
        writer.print("event: " + event + "\n");
        for (String line : data.split("\n")) writer.print("data: " + line + "\n");
        writer.print("\n");
        writer.flush();
    }

    // ------------------------------------------------------------------ json helpers

    private ObjectNode endpointJson(Model.EndpointRow e, String secretToRevealOnce) {
        ObjectNode out = object("id", e.id().toString())
                .put("url", e.url())
                .put("active", e.active())
                .put("created_at", e.createdAt().toString())
                .put("updated_at", e.updatedAt().toString());
        if (e.rateLimitPerMin() != null) out.put("rate_limit_per_min", e.rateLimitPerMin());
        if (secretToRevealOnce != null) out.put("secret", secretToRevealOnce);
        return out;
    }

    private ObjectNode eventSummaryJson(Model.EventRow e) {
        ObjectNode out = object("id", e.id().toString())
                .put("event_id", e.id().toString())
                .put("type", e.type())
                .put("created_at", e.createdAt().toString());
        if (e.idempotencyKey() != null) out.put("idempotency_key", e.idempotencyKey());
        return out;
    }

    private ObjectNode eventWithDeliveriesJson(Model.EventRow e, List<Model.DeliveryRow> eventDeliveries) {
        ObjectNode out = object("id", e.id().toString())
                .put("event_id", e.id().toString())
                .put("type", e.type())
                .put("created_at", e.createdAt().toString());
        out.set("payload", parsePayload(e.payloadJson()));
        if (e.idempotencyKey() != null) out.put("idempotency_key", e.idempotencyKey());
        ArrayNode arr = JSON.createArrayNode();
        for (Model.DeliveryRow d : eventDeliveries) arr.add(deliveryJson(d));
        out.set("deliveries", arr);
        return out;
    }

    private ObjectNode deliveryJson(Model.DeliveryRow d) {
        ObjectNode out = object("id", d.id().toString())
                .put("delivery_id", d.id().toString())
                .put("event_id", d.eventId().toString())
                .put("endpoint_id", d.endpointId().toString())
                .put("status", d.status().dbValue())
                .put("attempt_count", d.attemptCount())
                .put("next_attempt_at", d.nextAttemptAt() == null ? null : d.nextAttemptAt().toString())
                .put("created_at", d.createdAt().toString())
                .put("updated_at", d.updatedAt().toString());
        if (d.lastError() != null) out.put("last_error", d.lastError());
        return out;
    }

    private ObjectNode attemptJson(Model.AttemptRow a) {
        ObjectNode out = object("id", a.id().toString())
                .put("delivery_id", a.deliveryId().toString())
                .put("event_id", a.eventId().toString())
                .put("endpoint_id", a.endpointId().toString())
                .put("attempt_number", a.attemptNumber())
                .put("status", a.status())
                .put("latency_ms", a.latencyMs())
                .put("attempted_at", a.attemptedAt().toString());
        if (a.responseCode() != null) out.put("response_code", a.responseCode());
        if (a.responseExcerpt() != null) out.put("response_excerpt", a.responseExcerpt());
        if (a.error() != null) out.put("error", a.error());
        return out;
    }

    private ObjectNode dlqJson(DlqRepository.DlqView v) {
        Model.DlqRow e = v.entry();
        ObjectNode out = object("id", e.id().toString())
                .put("delivery_id", e.deliveryId().toString())
                .put("event_id", e.eventId().toString())
                .put("endpoint_id", e.endpointId().toString())
                .put("attempt_id", e.attemptId() == null ? null : e.attemptId().toString())
                .put("endpoint_url", v.endpointUrl())
                .put("event_type", v.eventType())
                .put("reason", e.reason())
                .put("attempt_count", v.attemptCount())
                .put("created_at", e.createdAt().toString());
        out.set("payload", parsePayload(v.payloadJson()));
        if (e.replayedAt() != null) out.put("replayed_at", e.replayedAt().toString());
        return out;
    }

    private static ObjectNode object(Object... keyValues) {
        ObjectNode node = JSON.createObjectNode();
        for (int i = 0; i < keyValues.length; i += 2) {
            String key = (String) keyValues[i];
            Object value = keyValues[i + 1];
            if (value instanceof String s) node.put(key, s);
            else if (value instanceof Boolean b) node.put(key, b);
            else if (value instanceof Number n) node.put(key, n.longValue());
            else if (value instanceof JsonNode j) node.set(key, j);
            else if (value == null) node.putNull(key);
            else node.put(key, String.valueOf(value));
        }
        return node;
    }

    private static ObjectNode errorJson(String code, String message) {
        return object("error", code, "message", message);
    }

    private void json(Context ctx, int status, JsonNode body) {
        try {
            ctx.status(status).contentType("application/json; charset=utf-8")
                    .result(JSON.writeValueAsString(body));
        } catch (IOException e) {
            throw new IllegalStateException("failed to serialize response", e);
        }
    }

    private JsonNode parsePayload(String payloadJson) {
        try {
            return JSON.readTree(payloadJson);
        } catch (IOException e) {
            return JSON.getNodeFactory().textNode(payloadJson);
        }
    }

    private JsonNode readJsonBody(Context ctx) {
        String raw = ctx.body();
        if (raw == null || raw.isBlank()) return JSON.createObjectNode();
        try {
            JsonNode node = JSON.readTree(raw);
            if (!node.isObject()) throw ApiException.badRequest("request body must be a JSON object");
            return node;
        } catch (ApiException e) {
            throw e;
        } catch (IOException e) {
            throw ApiException.badRequest("request body is not valid JSON");
        }
    }

    private static String textField(JsonNode body, String field) {
        JsonNode n = body.get(field);
        return n == null || n.isNull() ? null : n.asText(null);
    }

    private static String firstText(JsonNode body, String... fields) {
        for (String f : fields) {
            String v = textField(body, f);
            if (v != null) return v;
        }
        return null;
    }

    private UUID parseUuid(Context ctx, String param) {
        return parseUuidValue(ctx.pathParam(param), param);
    }

    private UUID parseUuidValue(String raw, String field) {
        try {
            return UUID.fromString(raw.trim());
        } catch (Exception e) {
            throw ApiException.badRequest(field + " must be a UUID");
        }
    }

    private int limitParam(Context ctx, int fallback) {
        String raw = ctx.queryParam("limit");
        if (raw == null) return fallback;
        try {
            return Math.max(1, Math.min(500, Integer.parseInt(raw)));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private long safePending() {
        try { return deliveries.pendingCount(); } catch (RuntimeException e) { return 0; }
    }

    private long safeDlqOpen() {
        try { return dlq.openCount(); } catch (RuntimeException e) { return 0; }
    }

    private static String generateSecret() {
        byte[] bytes = new byte[24];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder("whsec_");
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private String loadDashboard() {
        try (InputStream in = App.class.getResourceAsStream("/static/index.html")) {
            if (in == null) return "<h1>javahook</h1>";
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "<h1>javahook</h1>";
        }
    }

}
