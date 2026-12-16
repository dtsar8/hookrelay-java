package io.javahook.worker;

import io.javahook.Config;
import io.javahook.domain.Model;
import io.javahook.security.HmacSigner;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

/** Performs one HTTP delivery attempt with HMAC signature headers. */
public final class HttpDeliverer {
    private final HttpClient client;
    private final Config config;

    public HttpDeliverer(Config config) {
        this.config = config;
        this.client = HttpClient.newBuilder()
                .connectTimeout(config.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public record Result(boolean success, Integer statusCode, String responseExcerpt,
                         String error, long latencyMs) {}

    public Result deliver(Model.ClaimedDelivery claimed, int attemptNumber) {
        Model.EventRow event = claimed.event();
        Model.EndpointRow endpoint = claimed.endpoint();
        byte[] body = event.payloadJson().getBytes(StandardCharsets.UTF_8);
        long timestamp = Instant.now().getEpochSecond();
        String signature = HmacSigner.sign(endpoint.secret(), timestamp, body);

        HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint.url()))
                .timeout(config.httpTimeout())
                .header("Content-Type", "application/json")
                .header("X-Event-Id", event.id().toString())
                .header("X-Event-Type", event.type())
                .header("X-Delivery-Id", claimed.delivery().id().toString())
                .header("X-Attempt", Integer.toString(attemptNumber))
                .header("X-Timestamp", Long.toString(timestamp))
                .header("X-Signature", "v1=" + signature)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();

        long started = System.nanoTime();
        try {
            HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            long latencyMs = Duration.ofNanos(System.nanoTime() - started).toMillis();
            String excerpt = truncate(new String(response.body(), StandardCharsets.UTF_8), 512);
            boolean success = response.statusCode() >= 200 && response.statusCode() < 300;
            return new Result(success, response.statusCode(), excerpt,
                    success ? null : "http " + response.statusCode(), latencyMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            long latencyMs = Duration.ofNanos(System.nanoTime() - started).toMillis();
            return new Result(false, null, null, "interrupted", latencyMs);
        } catch (Exception e) {
            long latencyMs = Duration.ofNanos(System.nanoTime() - started).toMillis();
            String msg = e.getClass().getSimpleName() + ": " + e.getMessage();
            return new Result(false, null, null, msg, latencyMs);
        }
    }

    private static String truncate(String s, int max) {
        return s == null ? null : (s.length() <= max ? s : s.substring(0, max));
    }
}
