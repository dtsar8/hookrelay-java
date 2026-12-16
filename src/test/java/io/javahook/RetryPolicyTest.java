package io.javahook;

import io.javahook.worker.RetryPolicy;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class RetryPolicyTest {
    private final RetryPolicy exact = new RetryPolicy(Config.DEFAULT_RETRY_SCHEDULE, () -> 1.0);

    @Test
    void defaultScheduleMatchesSpec() {
        assertEquals(java.util.List.of(
                Duration.ofSeconds(5), Duration.ofMinutes(5), Duration.ofMinutes(30),
                Duration.ofHours(2), Duration.ofHours(5), Duration.ofHours(10)),
                Config.DEFAULT_RETRY_SCHEDULE);
        assertEquals(7, exact.maxAttempts());
    }

    @Test
    void delaysFollowSchedule() {
        assertEquals(Duration.ofSeconds(5), exact.nextDelay(1).orElseThrow());
        assertEquals(Duration.ofMinutes(5), exact.nextDelay(2).orElseThrow());
        assertEquals(Duration.ofMinutes(30), exact.nextDelay(3).orElseThrow());
        assertEquals(Duration.ofHours(2), exact.nextDelay(4).orElseThrow());
        assertEquals(Duration.ofHours(5), exact.nextDelay(5).orElseThrow());
        assertEquals(Duration.ofHours(10), exact.nextDelay(6).orElseThrow());
    }

    @Test
    void seventhFailureIsTerminal() {
        assertTrue(exact.nextDelay(7).isEmpty());
        assertTrue(exact.isTerminal(7));
        assertFalse(exact.isTerminal(6));
    }

    @Test
    void jitterStaysWithinTwentyPercent() {
        RetryPolicy jittery = new RetryPolicy(Config.DEFAULT_RETRY_SCHEDULE);
        for (int attempt = 1; attempt <= 6; attempt++) {
            Optional<Duration> delay = jittery.nextDelay(attempt);
            assertTrue(delay.isPresent());
            Duration base = Config.DEFAULT_RETRY_SCHEDULE.get(attempt - 1);
            assertTrue(delay.get().toMillis() >= base.toMillis() * 0.8 - 1, "below jitter band");
            assertTrue(delay.get().toMillis() <= base.toMillis() * 1.2 + 1, "above jitter band");
        }
    }
}
