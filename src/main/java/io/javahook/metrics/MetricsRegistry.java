package io.javahook.metrics;

import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;

/** Minimal in-process metrics rendered in Prometheus text exposition format. */
public final class MetricsRegistry {
    private static final double[] BUCKETS = {0.005, 0.01, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10};

    private final ConcurrentMap<String, AtomicLong> counters = new ConcurrentHashMap<>();
    private final AtomicLong[] bucketCounts = new AtomicLong[BUCKETS.length];
    private final AtomicLong durationCount = new AtomicLong();
    private final AtomicLong durationSumMillis = new AtomicLong();

    public MetricsRegistry() {
        Arrays.setAll(bucketCounts, i -> new AtomicLong());
    }

    public void incDelivery(String status) {
        counters.computeIfAbsent("webhook_delivery_total{status=\"" + status + "\"}",
                k -> new AtomicLong()).incrementAndGet();
    }

    public void observeDurationMillis(long millis) {
        double seconds = millis / 1000.0;
        durationCount.incrementAndGet();
        durationSumMillis.addAndGet(millis);
        for (int i = 0; i < BUCKETS.length; i++) {
            if (seconds <= BUCKETS[i]) bucketCounts[i].incrementAndGet();
        }
    }

    public String renderPrometheus(long pendingDeliveries, long openDlqEntries) {
        StringBuilder sb = new StringBuilder();
        sb.append("# HELP webhook_delivery_total Total delivery attempts by outcome\n");
        sb.append("# TYPE webhook_delivery_total counter\n");
        counters.entrySet().stream().sorted(java.util.Map.Entry.comparingByKey()).forEach(e ->
                sb.append(e.getKey()).append(' ').append(e.getValue().get()).append('\n'));
        sb.append("# HELP webhook_delivery_duration_seconds Delivery attempt latency\n");
        sb.append("# TYPE webhook_delivery_duration_seconds histogram\n");
        for (int i = 0; i < BUCKETS.length; i++) {
            sb.append(String.format(Locale.ROOT,
                    "webhook_delivery_duration_seconds_bucket{le=\"%s\"} %d%n",
                    formatBucket(BUCKETS[i]), bucketCounts[i].get()));
        }
        sb.append("webhook_delivery_duration_seconds_bucket{le=\"+Inf\"} ")
                .append(durationCount.get()).append('\n');
        sb.append("webhook_delivery_duration_seconds_sum ")
                .append(String.format(Locale.ROOT, "%.3f", durationSumMillis.get() / 1000.0)).append('\n');
        sb.append("webhook_delivery_duration_seconds_count ").append(durationCount.get()).append('\n');
        sb.append("# HELP webhook_deliveries_pending Deliveries waiting for an attempt\n");
        sb.append("# TYPE webhook_deliveries_pending gauge\n");
        sb.append("webhook_deliveries_pending ").append(pendingDeliveries).append('\n');
        sb.append("# HELP webhook_dlq_entries_open Open DLQ entries\n");
        sb.append("# TYPE webhook_dlq_entries_open gauge\n");
        sb.append("webhook_dlq_entries_open ").append(openDlqEntries).append('\n');
        return sb.toString();
    }

    private static String formatBucket(double v) {
        return v == Math.floor(v) ? Long.toString((long) v) : Double.toString(v);
    }
}
