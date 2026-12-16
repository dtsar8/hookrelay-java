package io.javahook;

import io.javahook.worker.RateLimiter;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RateLimiterTest {
    @Test
    void enforcesPerEndpointLimitPerMinute() {
        RateLimiter limiter = new RateLimiter();
        UUID endpoint = UUID.randomUUID();
        Instant t0 = Instant.parse("2026-01-01T00:00:00Z");
        assertTrue(limiter.tryAcquire(endpoint, 2, t0));
        assertTrue(limiter.tryAcquire(endpoint, 2, t0.plusSeconds(1)));
        assertFalse(limiter.tryAcquire(endpoint, 2, t0.plusSeconds(2)));
        // Other endpoints are unaffected.
        assertTrue(limiter.tryAcquire(UUID.randomUUID(), 2, t0.plusSeconds(2)));
        // Window slides after 60s.
        assertTrue(limiter.tryAcquire(endpoint, 2, t0.plusSeconds(61)));
    }

    @Test
    void nullLimitIsUnlimited() {
        RateLimiter limiter = new RateLimiter();
        UUID endpoint = UUID.randomUUID();
        Instant t0 = Instant.now();
        for (int i = 0; i < 100; i++) {
            assertTrue(limiter.tryAcquire(endpoint, null, t0));
        }
    }
}
