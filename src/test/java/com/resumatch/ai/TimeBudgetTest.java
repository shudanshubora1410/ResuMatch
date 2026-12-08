package com.resumatch.ai;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The budget is the feature: a user-facing call may not outlive its deadline,
 * whatever the providers would like to do. These tests drive the arithmetic with
 * a fake clock and a scripted provider, so they are fast and exact rather than
 * "sleep three minutes and hope".
 */
class TimeBudgetTest {

    // ------------------------------------------------------------------ clock

    @Test
    void timeRunsDownAndStopsAtZero() {
        TimeBudget.MoveableClock clock = new TimeBudget.MoveableClock(Instant.parse("2026-01-01T00:00:00Z"));
        TimeBudget budget = TimeBudget.of(clock, 20);
        assertEquals(20_000, budget.remainingMillis());

        clock.advance(Duration.ofSeconds(5));
        assertEquals(15_000, budget.remainingMillis());

        clock.advance(Duration.ofSeconds(30));
        assertEquals(0, budget.remainingMillis(), "never negative");
        assertTrue(budget.isExpired());
    }

    @Test
    void zeroOrNegativeSecondsMeansUnlimited() {
        assertFalse(TimeBudget.ofSeconds(0).isLimited());
        assertFalse(TimeBudget.ofSeconds(-5).isLimited());
        assertTrue(TimeBudget.unlimited().isLimited() == false);
        assertEquals(Long.MAX_VALUE, TimeBudget.unlimited().remainingMillis());
    }

    // ------------------------------------------------------------------ attempts

    @Test
    void anAttemptTimeoutNeverExceedsWhatIsLeft() {
        TimeBudget.MoveableClock clock = new TimeBudget.MoveableClock(Instant.parse("2026-01-01T00:00:00Z"));
        TimeBudget budget = TimeBudget.of(clock, 20);

        // The budget is the ceiling: with 20 s left, a 60 s request is cut to 20.
        assertEquals(20, budget.attemptTimeoutSeconds(60, 2));

        clock.advance(Duration.ofSeconds(15));
        // 5 s left, so a 60 s request would be cut to 5 s.
        assertEquals(5, budget.attemptTimeoutSeconds(60, 2));

        clock.advance(Duration.ofSeconds(10));
        // Spent: fall back to the floor rather than asking for 0 seconds.
        assertEquals(2, budget.attemptTimeoutSeconds(60, 2));
    }

    @Test
    void aRetryIsNotStartedWhenWaitPlusAttemptWouldOverrun() {
        TimeBudget.MoveableClock clock = new TimeBudget.MoveableClock(Instant.parse("2026-01-01T00:00:00Z"));
        TimeBudget budget = TimeBudget.of(clock, 20);

        // 8 s backoff plus a 5 s attempt fits with 15 s left.
        assertTrue(budget.allows(8_000, 5_000));

        clock.advance(Duration.ofSeconds(10));
        // 10 s left: 8 + 5 does not fit, so the retry must not be started.
        assertFalse(budget.allows(8_000, 5_000));
    }

    // --------------------------------------------------------------- the service

    /** A provider that burns wall-clock time and never answers. */
    private static class SlowFailingProvider implements AiProvider {
        final AtomicInteger calls = new AtomicInteger();
        private final TimeBudget.MoveableClock clock;
        private final long burnMillis;

        SlowFailingProvider(TimeBudget.MoveableClock clock, long burnMillis) {
            this.clock = clock;
            this.burnMillis = burnMillis;
        }

        @Override public String name() { return "gemini"; }
        @Override public boolean isConfigured() { return true; }

        @Override public Optional<String> generate(String s, String u, double t, int m) {
            calls.incrementAndGet();
            clock.advanceMillis(burnMillis);
            return Optional.empty();
        }

        @Override public Optional<String> generate(String s, String u, double t, int m, int timeoutSeconds) {
            return generate(s, u, t, m);
        }

        @Override public Optional<String> generate(String s, String u, double t, int m,
                                                   int timeoutSeconds, RetryPolicy.Budget budget) {
            calls.incrementAndGet();
            clock.advanceMillis(burnMillis);
            return Optional.empty();
        }

        @Override public Optional<double[]> embed(String text) { return Optional.empty(); }
    }

    /** A provider that answers after a fixed simulated wait. */
    private static class SlowGoodProvider implements AiProvider {
        final AtomicInteger calls = new AtomicInteger();
        private final TimeBudget.MoveableClock clock;
        private final long burnMillis;
        private final String answer;

        SlowGoodProvider(TimeBudget.MoveableClock clock, long burnMillis, String answer) {
            this.clock = clock;
            this.burnMillis = burnMillis;
            this.answer = answer;
        }

        @Override public String name() { return "gemini"; }
        @Override public boolean isConfigured() { return true; }

        @Override public Optional<String> generate(String s, String u, double t, int m) {
            calls.incrementAndGet();
            clock.advanceMillis(burnMillis);
            return Optional.of(answer);
        }

        @Override public Optional<String> generate(String s, String u, double t, int m, int timeoutSeconds) {
            return generate(s, u, t, m);
        }

        @Override public Optional<String> generate(String s, String u, double t, int m,
                                                   int timeoutSeconds, RetryPolicy.Budget budget) {
            calls.incrementAndGet();
            clock.advanceMillis(burnMillis);
            return Optional.of(answer);
        }

        @Override public Optional<double[]> embed(String text) { return Optional.empty(); }
    }

    @Test
    void everyAttemptTimingOutStillRespectsTheBudget() {
        TimeBudget.MoveableClock clock = new TimeBudget.MoveableClock(Instant.parse("2026-01-01T00:00:00Z"));
        SlowFailingProvider slow = new SlowFailingProvider(clock, 20_000);
        AiService ai = AiService.forTests(List.of(slow), "gemini", "gemini", false, 8, 20);

        long start = clock.instant().toEpochMilli();
        Optional<String> out = ai.generateWithin("s", "u", 0.0, 100, TimeBudget.of(clock, 20));
        long elapsed = clock.instant().toEpochMilli() - start;

        assertTrue(out.isEmpty());
        assertTrue(elapsed <= 20_000 + 500, "elapsed " + elapsed + " ms exceeded the budget");
        assertEquals(1, slow.calls.get(),
                "a second attempt cannot fit, so it must not be made");
        assertEquals("AI busy, time budget used", ai.lastInteractiveFailure());
    }

    @Test
    void theFallbackIsSkippedWhenThePrimaryUsedTheWholeBudget() {
        TimeBudget.MoveableClock clock = new TimeBudget.MoveableClock(Instant.parse("2026-01-01T00:00:00Z"));
        SlowFailingProvider primary = new SlowFailingProvider(clock, 20_000);

        // A second, different provider that would answer instantly if asked.
        AtomicInteger fallbackCalls = new AtomicInteger();
        AiProvider fallback = new AiProvider() {
            @Override public String name() { return "groq"; }
            @Override public boolean isConfigured() { return true; }
            @Override public Optional<String> generate(String s, String u, double t, int m) {
                fallbackCalls.incrementAndGet();
                return Optional.of("should not be used");
            }
            @Override public Optional<double[]> embed(String text) { return Optional.empty(); }
        };

        AiService ai = AiService.forTests(List.of(primary, fallback), "gemini", "gemini", true, 8, 20);
        Optional<String> out = ai.generateWithin("s", "u", 0.0, 100, TimeBudget.of(clock, 20));

        assertTrue(out.isEmpty());
        assertEquals(0, fallbackCalls.get(),
                "with no time left the fallback must not be called");
        assertEquals("AI busy, time budget used", ai.lastInteractiveFailure());
    }

    @Test
    void theFallbackRunsWhenThereIsStillTime() {
        TimeBudget.MoveableClock clock = new TimeBudget.MoveableClock(Instant.parse("2026-01-01T00:00:00Z"));
        SlowFailingProvider primary = new SlowFailingProvider(clock, 3_000);

        AiProvider fallback = new AiProvider() {
            @Override public String name() { return "groq"; }
            @Override public boolean isConfigured() { return true; }
            @Override public Optional<String> generate(String s, String u, double t, int m) {
                return Optional.of("fallback answer");
            }
            @Override public Optional<double[]> embed(String text) { return Optional.empty(); }
        };

        AiService ai = AiService.forTests(List.of(primary, fallback), "gemini", "gemini", true, 8, 20);
        Optional<String> out = ai.generateWithin("s", "u", 0.0, 100, TimeBudget.of(clock, 20));

        assertEquals(Optional.of("fallback answer"), out);
        assertNull(ai.lastInteractiveFailure(), "a successful call leaves no failure reason");
    }

    @Test
    void aFastProviderIsUnaffectedByTheBudget() {
        TimeBudget.MoveableClock clock = new TimeBudget.MoveableClock(Instant.parse("2026-01-01T00:00:00Z"));
        SlowGoodProvider good = new SlowGoodProvider(clock, 1_500, "{\"ok\":true}");
        AiService ai = AiService.forTests(List.of(good), "gemini", "gemini", false, 8, 20);

        assertEquals(Optional.of("{\"ok\":true}"), ai.generateInteractive("s", "u", 0.0, 100));
        assertEquals(1, good.calls.get());
    }

    @Test
    void theDefaultBudgetIsTwentySeconds() {
        assertEquals(20L, AiService.DEFAULT_INTERACTIVE_BUDGET_SECONDS);
    }

    @Test
    void theNormalPathKeepsItsLongTimeout() {
        // Background work must not inherit the interactive ceiling. An unlimited
        // budget answers "carry on" to everything.
        RetryPolicy.Budget unlimited = RetryPolicy.Budget.unlimited();
        assertEquals(Long.MAX_VALUE, unlimited.remainingMillis());
        assertTrue(unlimited.allowsAttempt(60_000));
        assertTrue(unlimited.allows(30_000, 60_000));
        assertEquals(60, unlimited.attemptTimeoutSeconds(60, 2));
    }
}
