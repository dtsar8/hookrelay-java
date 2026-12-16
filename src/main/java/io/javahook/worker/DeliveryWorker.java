package io.javahook.worker;

import io.javahook.Config;
import io.javahook.db.DeliveryRepository;
import io.javahook.db.DlqRepository;
import io.javahook.db.EndpointRepository;
import io.javahook.db.EventRepository;
import io.javahook.domain.Model;
import io.javahook.metrics.MetricsRegistry;
import io.javahook.security.SsrfGuard;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Polling delivery worker. A scheduler claims due deliveries with
 * FOR UPDATE SKIP LOCKED and hands them to a fixed thread pool. Backpressure is
 * bounded by the pool size plus the claim batch; stranded in-flight rows are
 * reclaimed after the in-flight timeout.
 */
public final class DeliveryWorker implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(DeliveryWorker.class);

    private final Config config;
    private final EventRepository events;
    private final EndpointRepository endpoints;
    private final DeliveryRepository deliveries;
    private final DlqRepository dlq;
    private final HttpDeliverer http;
    private final RetryPolicy retryPolicy;
    private final RateLimiter rateLimiter;
    private final MetricsRegistry metrics;

    private final ExecutorService pool;
    private final ScheduledExecutorService scheduler;

    public DeliveryWorker(Config config, EventRepository events, EndpointRepository endpoints,
                          DeliveryRepository deliveries, DlqRepository dlq,
                          HttpDeliverer http, RetryPolicy retryPolicy,
                          RateLimiter rateLimiter, MetricsRegistry metrics) {
        this.config = config;
        this.events = events;
        this.endpoints = endpoints;
        this.deliveries = deliveries;
        this.dlq = dlq;
        this.http = http;
        this.retryPolicy = retryPolicy;
        this.rateLimiter = rateLimiter;
        this.metrics = metrics;
        this.pool = Executors.newFixedThreadPool(config.workerThreads(), r -> {
            Thread t = new Thread(r, "javahook-worker");
            t.setDaemon(true);
            return t;
        });
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "javahook-scheduler");
            t.setDaemon(true);
            return t;
        });
    }

    public void start() {
        scheduler.scheduleWithFixedDelay(this::pollSafely, 0,
                config.pollIntervalMs(), TimeUnit.MILLISECONDS);
        log.info("worker started: threads={} pollMs={} maxAttempts={}",
                config.workerThreads(), config.pollIntervalMs(), retryPolicy.maxAttempts());
    }

    private void pollSafely() {
        try {
            poll();
        } catch (Exception e) {
            log.warn("worker poll failed: {}", e.toString());
        }
    }

    void poll() {
        if (config.dlqRetentionDays() > 0) {
            int purged = dlq.purgeExpired(Instant.now().minus(java.time.Duration.ofDays(config.dlqRetentionDays())));
            if (purged > 0) log.info("purged {} expired DLQ entries (retention {}d)", purged, config.dlqRetentionDays());
        }
        int rescued = deliveries.reclaimStuck(Instant.now().minus(config.inFlightTimeout()));
        if (rescued > 0) log.info("reclaimed {} stranded in-flight deliveries", rescued);

        List<Model.DeliveryRow> claimed = deliveries.claimDue(config.workerThreads());
        for (Model.DeliveryRow delivery : claimed) {
            Optional<Model.EventRow> event = events.findById(delivery.eventId());
            Optional<Model.EndpointRow> endpoint = endpoints.findById(delivery.endpointId());
            if (event.isEmpty() || endpoint.isEmpty()) {
                log.warn("delivery {} missing event/endpoint, postponing 60s", delivery.id());
                deliveries.postpone(delivery.id(), Instant.now().plusSeconds(60));
                continue;
            }
            Model.ClaimedDelivery snapshot = new Model.ClaimedDelivery(delivery, event.get(), endpoint.get());
            try {
                pool.submit(() -> deliverOne(snapshot));
            } catch (RuntimeException e) {
                log.warn("worker pool rejected delivery {}: {}", delivery.id(), e.toString());
                deliveries.postpone(delivery.id(), Instant.now().plusSeconds(5));
            }
        }
    }

    void deliverOne(Model.ClaimedDelivery claimed) {
        Model.DeliveryRow delivery = claimed.delivery();
        Model.EndpointRow endpoint = claimed.endpoint();
        int attemptNumber = delivery.attemptCount() + 1;
        try {
            if (!rateLimiter.tryAcquire(endpoint.id(), endpoint.rateLimitPerMin(), Instant.now())) {
                deliveries.postpone(delivery.id(), Instant.now().plusSeconds(5));
                return;
            }
            String ssrfError = SsrfGuard.checkForDelivery(endpoint.url(), config.allowPrivateUrls());
            if (ssrfError != null) {
                recordFailure(claimed, attemptNumber, null, null, ssrfError, 0);
                return;
            }
            HttpDeliverer.Result result = http.deliver(claimed, attemptNumber);
            if (result.success()) {
                deliveries.recordDelivered(delivery.id(), attemptNumber,
                        result.statusCode(), result.responseExcerpt(), result.latencyMs());
                metrics.incDelivery("delivered");
                metrics.observeDurationMillis(result.latencyMs());
                log.info("delivered event={} endpoint={} attempt={} status={} latencyMs={}",
                        claimed.event().id(), endpoint.id(), attemptNumber,
                        result.statusCode(), result.latencyMs());
            } else {
                recordFailure(claimed, attemptNumber, result.statusCode(),
                        result.responseExcerpt(), result.error(), result.latencyMs());
            }
        } catch (Exception e) {
            // Leave the row in_flight; reclaimStuck will rescue it after the timeout.
            log.error("unexpected failure delivering {} attempt {}", delivery.id(), attemptNumber, e);
        }
    }

    private void recordFailure(Model.ClaimedDelivery claimed, int attemptNumber, Integer statusCode,
                               String excerpt, String error, long latencyMs) {
        Model.DeliveryRow delivery = claimed.delivery();
        metrics.incDelivery("failed");
        metrics.observeDurationMillis(latencyMs);
        if (retryPolicy.isTerminal(attemptNumber)) {
            deliveries.recordFailed(delivery.id(), delivery.eventId(), delivery.endpointId(),
                    attemptNumber, statusCode, excerpt, error, latencyMs, true, Instant.now());
            metrics.incDelivery("dlq");
            log.warn("delivery {} exhausted retries (attempt {}), moved to DLQ: {}",
                    delivery.id(), attemptNumber, error);
        } else {
            Instant next = retryPolicy.nextAttemptAt(Instant.now(), attemptNumber);
            deliveries.recordFailed(delivery.id(), delivery.eventId(), delivery.endpointId(),
                    attemptNumber, statusCode, excerpt, error, latencyMs, false, next);
            log.info("delivery {} attempt {} failed ({}), retry at {}", delivery.id(), attemptNumber, error, next);
        }
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
        pool.shutdown();
        try {
            if (!pool.awaitTermination(5, TimeUnit.SECONDS)) pool.shutdownNow();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
