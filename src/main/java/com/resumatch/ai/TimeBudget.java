package com.resumatch.ai;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.LongSupplier;

/**
 * A wall-clock deadline for one user-facing AI call.
 *
 * <p>Written after a real request waited about three and a half minutes: Gemini
 * answered 503 and then timed out on each of four attempts, each attempt allowed
 * its full 60 s, and only then did the fallback run. The page was still loading.
 * No user should ever wait that long for a page action that has a deterministic
 * fallback sitting behind it.</p>
 *
 * <p>A budget is a promise about the <em>whole</em> call, not about one HTTP
 * request inside it. It covers every attempt, every backoff wait and the
 * fallback provider. Each attempt is given {@code min(normalTimeout,
 * timeRemaining)}, a retry is not started when the wait plus the attempt would
 * overrun, and once the budget is gone nothing else is tried.</p>
 *
 * <p>The clock is injectable so a test can prove the arithmetic without
 * sleeping; {@link #remainingMillis()} alone is enough to drive the loop.</p>
 */
public final class TimeBudget {

    /** No deadline: behaves like the old code, for background and calibration work. */
    private static final TimeBudget UNLIMITED = new TimeBudget(null, null, 0);

    private final Clock clock;
    private final Instant deadline;
    private final long budgetSeconds;

    private TimeBudget(Clock clock, Instant deadline, long budgetSeconds) {
        this.clock = clock;
        this.deadline = deadline;
        this.budgetSeconds = budgetSeconds;
    }

    /** A budget of {@code seconds} from now. Zero or negative means unlimited. */
    public static TimeBudget of(Clock clock, long seconds) {
        if (clock == null || seconds <= 0) {
            return UNLIMITED;
        }
        return new TimeBudget(clock, clock.instant().plusSeconds(seconds), seconds);
    }

    /** A budget against the system clock. */
    public static TimeBudget ofSeconds(long seconds) {
        return of(Clock.systemUTC(), seconds);
    }

    /** No deadline. Every check answers "yes, carry on". */
    public static TimeBudget unlimited() {
        return UNLIMITED;
    }

    public boolean isLimited() {
        return deadline != null;
    }

    public long budgetSeconds() {
        return budgetSeconds;
    }

    /** Milliseconds left, never negative. {@link Long#MAX_VALUE} when unlimited. */
    public long remainingMillis() {
        if (deadline == null) {
            return Long.MAX_VALUE;
        }
        long ms = Duration.between(clock.instant(), deadline).toMillis();
        return Math.max(0L, ms);
    }

    /** Seconds left, rounded down, at least 0. */
    public long remainingSeconds() {
        return remainingMillis() / 1000L;
    }

    /** True when there is no time left at all. */
    public boolean isExpired() {
        return remainingMillis() <= 0L;
    }

    /**
     * The timeout one HTTP attempt may use: the provider's normal timeout, cut
     * down to whatever is left. Never below {@code floorSeconds}, because a
     * sub-second HTTP timeout is a guaranteed failure rather than a fast one.
     */
    public int attemptTimeoutSeconds(int normalSeconds, int floorSeconds) {
        if (!isLimited()) {
            return Math.max(1, normalSeconds);
        }
        long left = remainingMillis();
        if (left <= 0) {
            return Math.max(1, floorSeconds);
        }
        // Round UP: with 19.6 s left a 20 s timeout is still the right request,
        // and shaving it to 19 s for no reason makes a working call look slow.
        // The overrun this allows is under one second, which the retry check
        // still accounts for.
        long leftCeiling = (left + 999L) / 1000L;
        return (int) Math.max(Math.max(1, floorSeconds), Math.min(normalSeconds, leftCeiling));
    }

    /**
     * True when waiting {@code waitMillis} and then spending up to
     * {@code attemptMillis} would still finish inside the budget. A retry that
     * cannot finish is not worth starting: it burns the quota and delays the
     * answer the user is waiting for.
     */
    public boolean allows(long waitMillis, long attemptMillis) {
        if (!isLimited()) {
            return true;
        }
        return remainingMillis() >= Math.max(0L, waitMillis) + Math.max(0L, attemptMillis);
    }

    /** Convenience: is there room for one more attempt of this length, no wait? */
    public boolean allowsAttempt(long attemptMillis) {
        return allows(0L, attemptMillis);
    }

    /** Human sentence for the log and for the page. */
    public String describe() {
        return isLimited() ? budgetSeconds + " s time budget used up" : "no budget";
    }

    @Override
    public String toString() {
        return "TimeBudget{" + (isLimited() ? remainingMillis() + " ms left of " + budgetSeconds + " s"
                : "unlimited") + '}';
    }

    /** A clock that can be wound, for tests. */
    public static final class MoveableClock extends Clock {
        private Instant now;

        public MoveableClock(Instant start) {
            this.now = start == null ? Instant.EPOCH : start;
        }

        public void advance(Duration d) {
            now = now.plus(d);
        }

        public void advanceMillis(long ms) {
            advance(Duration.ofMillis(ms));
        }

        @Override
        public java.time.ZoneId getZone() {
            return java.time.ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
