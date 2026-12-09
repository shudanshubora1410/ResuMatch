package com.resumatch.common;

import com.resumatch.jd.JdRateLimiter;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The shared limiter, plus proof that moving "Check a job" onto it did not change
 * that feature's behaviour. The second half of this file is the regression test
 * for a refactor: the first half is the new feature's own contract.
 */
class SlidingWindowRateLimiterTest {

    private static class MoveableClock extends Clock {
        private Instant now;
        MoveableClock(Instant start) { this.now = start; }
        void advance(Duration d) { now = now.plus(d); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private static final Instant START = Instant.parse("2026-01-01T09:00:00Z");
    private static final Long SEEKER = 5L;

    // ------------------------------------------------------------ the new piece

    @Test
    void sixRunsAreAllowedAndTheSeventhIsNot() {
        SlidingWindowRateLimiter l = new SlidingWindowRateLimiter();
        for (int i = 1; i <= 6; i++) {
            assertTrue(l.tryAcquire("coach", SEEKER, 6), "run " + i + " should be allowed");
        }
        assertFalse(l.tryAcquire("coach", SEEKER, 6), "the seventh must be blocked");
        assertTrue(l.isLimited("coach", SEEKER, 6));
        assertEquals(6, l.countInWindow("coach", SEEKER));
    }

    @Test
    void aRejectedRunDoesNotPushTheResetTimeBack() {
        SlidingWindowRateLimiter l = new SlidingWindowRateLimiter();
        for (int i = 0; i < 6; i++) {
            l.tryAcquire("coach", SEEKER, 6);
        }
        long before = l.secondsUntilFree("coach", SEEKER, 6);
        for (int i = 0; i < 10; i++) {
            assertFalse(l.tryAcquire("coach", SEEKER, 6));
        }
        assertEquals(before, l.secondsUntilFree("coach", SEEKER, 6),
                "hammering the button must not extend the wait");
    }

    @Test
    void theWindowActuallySlides() {
        MoveableClock clock = new MoveableClock(START);
        SlidingWindowRateLimiter l = new SlidingWindowRateLimiter(clock, Duration.ofHours(1));
        for (int i = 0; i < 6; i++) {
            l.tryAcquire("coach", SEEKER, 6);
        }
        assertTrue(l.isLimited("coach", SEEKER, 6));
        clock.advance(Duration.ofMinutes(59));
        assertTrue(l.isLimited("coach", SEEKER, 6), "still inside the hour");
        clock.advance(Duration.ofMinutes(1));
        assertFalse(l.isLimited("coach", SEEKER, 6), "one hour later the oldest has expired");
        assertTrue(l.tryAcquire("coach", SEEKER, 6));
    }

    @Test
    void differentActionsHaveSeparateAllowances() {
        SlidingWindowRateLimiter l = new SlidingWindowRateLimiter();
        for (int i = 0; i < 6; i++) {
            l.tryAcquire("coach", SEEKER, 6);
        }
        assertTrue(l.isLimited("coach", SEEKER, 6));
        // The same person can still check a job: separate feature, separate bucket.
        assertTrue(l.tryAcquire("jd-check", SEEKER, 10));
        assertEquals(1, l.countInWindow("jd-check", SEEKER));
        assertEquals(6, l.countInWindow("coach", SEEKER));
    }

    @Test
    void differentUsersHaveSeparateAllowances() {
        SlidingWindowRateLimiter l = new SlidingWindowRateLimiter();
        for (int i = 0; i < 6; i++) {
            l.tryAcquire("coach", SEEKER, 6);
        }
        assertFalse(l.isLimited("coach", 99L, 6));
        assertTrue(l.tryAcquire("coach", 99L, 6));
    }

    @Test
    void resetClearsOneUsersOneAction() {
        SlidingWindowRateLimiter l = new SlidingWindowRateLimiter();
        for (int i = 0; i < 6; i++) {
            l.tryAcquire("coach", SEEKER, 6);
            l.tryAcquire("coach", 99L, 6);
        }
        l.reset("coach", SEEKER);
        assertFalse(l.isLimited("coach", SEEKER, 6));
        assertTrue(l.isLimited("coach", 99L, 6));
    }

    // ------------------------------------------- the refactor kept JdRateLimiter

    @Test
    void theJdLimiterStillAllowsTenChecksAndBlocksTheEleventh() {
        JdRateLimiter limiter = new JdRateLimiter();
        for (int i = 1; i <= 10; i++) {
            assertTrue(limiter.tryAcquire(SEEKER), "check " + i + " should be allowed");
        }
        assertFalse(limiter.tryAcquire(SEEKER), "check 11 should be blocked");
        assertTrue(limiter.isLimited(SEEKER));
        assertEquals(10, limiter.maxPerWindow());
    }

    @Test
    void theJdLimiterIsStillPerSeekerAndStillAnHour() {
        MoveableClock clock = new MoveableClock(START);
        JdRateLimiter limiter = new JdRateLimiter(clock);
        for (int i = 0; i < 10; i++) {
            limiter.tryAcquire(SEEKER);
        }
        assertTrue(limiter.isLimited(SEEKER));
        assertFalse(limiter.isLimited(99L), "another seeker has their own allowance");
        clock.advance(Duration.ofMinutes(59));
        assertTrue(limiter.isLimited(SEEKER), "still inside the hour");
        clock.advance(Duration.ofMinutes(1));
        assertFalse(limiter.isLimited(SEEKER), "one hour later the oldest check has expired");
    }

    @Test
    void theJdLimiterDoesNotShareTheCoachsBucket() {
        SlidingWindowRateLimiter shared = new SlidingWindowRateLimiter();
        JdRateLimiter jd = new JdRateLimiter(shared, Clock.systemUTC(), 10);
        for (int i = 0; i < 10; i++) {
            assertTrue(jd.tryAcquire(SEEKER));
        }
        assertFalse(jd.tryAcquire(SEEKER));
        // The coach runs on the same instance but a different action name.
        assertTrue(shared.tryAcquire("coach", SEEKER, 6));
    }
}
