package io.javahook.worker;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

/**
 * Exponential-ish fixed backoff schedule with jitter (avoids thundering herd on a
 * recovering receiver). {@code attemptNumber} is 1-based: the attempt that just failed.
 * With the default 6-step schedule there are 7 attempts in total, then DLQ.
 */
public final class RetryPolicy {
    private final List<Duration> schedule;
    private final DoubleSupplier jitterFactor;

    public RetryPolicy(List<Duration> schedule) {
        this(schedule, () -> 0.8 + ThreadLocalRandom.current().nextDouble() * 0.4);
    }

    public RetryPolicy(List<Duration> schedule, DoubleSupplier jitterFactor) {
        if (schedule == null || schedule.isEmpty()) {
            throw new IllegalArgumentException("schedule must not be empty");
        }
        this.schedule = List.copyOf(schedule);
        this.jitterFactor = jitterFactor;
    }

    public List<Duration> schedule() {
        return schedule;
    }

    /** Total attempts including the first try: schedule steps + 1. */
    public int maxAttempts() {
        return schedule.size() + 1;
    }

    /** Delay before the next attempt after {@code failedAttempt} (1-based), or empty if terminal. */
    public Optional<Duration> nextDelay(int failedAttempt) {
        if (failedAttempt < 1 || failedAttempt > schedule.size()) {
            return Optional.empty();
        }
        Duration base = schedule.get(failedAttempt - 1);
        double factor = jitterFactor.getAsDouble();
        long millis = Math.max(1, Math.round(base.toMillis() * factor));
        return Optional.of(Duration.ofMillis(millis));
    }

    public boolean isTerminal(int failedAttempt) {
        return failedAttempt >= maxAttempts();
    }

    public Instant nextAttemptAt(Instant now, int failedAttempt) {
        return nextDelay(failedAttempt)
                .map(d -> now.plus(d))
                .orElseThrow(() -> new IllegalStateException("no retry after attempt " + failedAttempt));
    }
}
