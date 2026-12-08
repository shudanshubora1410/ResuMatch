package com.resumatch.jd;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The limit is 10 checks per seeker per hour. It exists so one person cannot
 * drive the AI bill, so the tests care about the boundary and about the window
 * actually moving.
 */
class JdRateLimiterTest {

    /** A clock we can wind forward. */
    private static class MoveableClock extends Clock {
        private Instant now;
        MoveableClock(Instant start) { this.now = start; }
        void advance(Duration d) { now = now.plus(d); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private static final Long SEEKER = 5L;

    @Test
    void theFirstTenChecksAreAllowedAndTheEleventhIsNot() {
        JdRateLimiter limiter = new JdRateLimiter();
        for (int i = 1; i <= 10; i++) {
            assertTrue(limiter.tryAcquire(SEEKER), "check " + i + " should be allowed");
        }
        assertFalse(limiter.tryAcquire(SEEKER), "check 11 should be blocked");
        assertTrue(limiter.isLimited(SEEKER));
    }

    @Test
    void aRejectedCheckDoesNotPushTheResetTimeBack() {
        JdRateLimiter limiter = new JdRateLimiter();
        for (int i = 0; i < 10; i++) {
            limiter.tryAcquire(SEEKER);
        }
        long before = limiter.secondsUntilFree(SEEKER);
        for (int i = 0; i < 5; i++) {
            assertFalse(limiter.tryAcquire(SEEKER));
        }
        assertEquals(before, limiter.secondsUntilFree(SEEKER),
                "hammering the button must not extend the wait");
    }

    @Test
    void theWindowIsAnHour() {
        MoveableClock clock = new MoveableClock(Instant.parse("2026-01-01T09:00:00Z"));
        JdRateLimiter limiter = new JdRateLimiter(clock);
        for (int i = 0; i < 10; i++) {
            limiter.tryAcquire(SEEKER);
        }
        assertTrue(limiter.isLimited(SEEKER));

        clock.advance(Duration.ofMinutes(59));
        assertTrue(limiter.isLimited(SEEKER), "still inside the hour");

        clock.advance(Duration.ofMinutes(1));
        assertFalse(limiter.isLimited(SEEKER), "one hour later the oldest check has expired");
        assertTrue(limiter.tryAcquire(SEEKER));
    }

    @Test
    void theLimitIsPerSeeker() {
        JdRateLimiter limiter = new JdRateLimiter();
        for (int i = 0; i < 10; i++) {
            limiter.tryAcquire(SEEKER);
        }
        assertTrue(limiter.isLimited(SEEKER));
        assertFalse(limiter.isLimited(99L), "another seeker has their own allowance");
        assertTrue(limiter.tryAcquire(99L));
    }

    @Test
    void secondsUntilFreeIsZeroWhenNotLimited() {
        JdRateLimiter limiter = new JdRateLimiter();
        limiter.tryAcquire(SEEKER);
        assertEquals(0, limiter.secondsUntilFree(SEEKER));
    }

    @Test
    void resetClearsOneSeekerOnly() {
        JdRateLimiter limiter = new JdRateLimiter();
        for (int i = 0; i < 10; i++) {
            limiter.tryAcquire(SEEKER);
            limiter.tryAcquire(99L);
        }
        limiter.reset(SEEKER);
        assertFalse(limiter.isLimited(SEEKER));
        assertTrue(limiter.isLimited(99L));
    }
}
