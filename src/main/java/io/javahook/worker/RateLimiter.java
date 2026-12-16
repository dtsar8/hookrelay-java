package io.javahook.worker;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * In-memory sliding-window limiter, per endpoint (single-binary deployment).
 * {@code perMinute == null} means unlimited. Exceeded deliveries are merely postponed
 * by the worker; they do not consume an attempt.
 */
public final class RateLimiter {
    private final ConcurrentMap<UUID, Deque<Instant>> hits = new ConcurrentHashMap<>();

    public boolean tryAcquire(UUID endpointId, Integer perMinute, Instant now) {
        if (perMinute == null || perMinute <= 0) return true;
        Deque<Instant> deque = hits.computeIfAbsent(endpointId, k -> new ArrayDeque<>());
        synchronized (deque) {
            Instant cutoff = now.minusSeconds(60);
            while (!deque.isEmpty() && deque.peekFirst().isBefore(cutoff)) {
                deque.pollFirst();
            }
            if (deque.size() >= perMinute) return false;
            deque.addLast(now);
            return true;
        }
    }
}
