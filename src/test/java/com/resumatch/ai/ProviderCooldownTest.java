package com.resumatch.ai;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A 403 must not be re-tried by every user action for the rest of the day, and a
 * provider that just failed four times must not be the first thing the next
 * request waits on. These tests pin the two pauses and the instant skip.
 */
class ProviderCooldownTest {

    private static final Instant T0 = Instant.parse("2026-01-01T09:00:00Z");

    @Test
    void a403PausesForFiveMinutes() {
        TimeBudget.MoveableClock clock = new TimeBudget.MoveableClock(T0);
        ProviderCooldown cd = new ProviderCooldown(clock);

        cd.recordStatus("groq", 403);
        assertTrue(cd.isPaused("groq"));

        clock.advance(Duration.ofMinutes(4));
        assertTrue(cd.isPaused("groq"), "still inside the five minutes");

        clock.advance(Duration.ofMinutes(1));
        assertFalse(cd.isPaused("groq"), "five minutes later it is worth trying again");
    }

    @Test
    void a401PausesForFiveMinutesToo() {
        ProviderCooldown cd = new ProviderCooldown(new TimeBudget.MoveableClock(T0));
        cd.recordStatus("gemini", 401);
        assertTrue(cd.isPaused("gemini"));
        assertEquals(300, cd.secondsRemaining("gemini"));
    }

    @Test
    void aCompleteFailurePausesForSixtySeconds() {
        TimeBudget.MoveableClock clock = new TimeBudget.MoveableClock(T0);
        ProviderCooldown cd = new ProviderCooldown(clock);

        cd.recordFailure("gemini");
        assertTrue(cd.isPaused("gemini"));
        assertTrue(cd.secondsRemaining("gemini") <= 60);

        clock.advance(Duration.ofSeconds(59));
        assertTrue(cd.isPaused("gemini"));

        clock.advance(Duration.ofSeconds(1));
        assertFalse(cd.isPaused("gemini"));
    }

    @Test
    void aFiveMinutePauseIsNotShortenedByALaterBlip() {
        TimeBudget.MoveableClock clock = new TimeBudget.MoveableClock(T0);
        ProviderCooldown cd = new ProviderCooldown(clock);

        cd.recordStatus("groq", 403);           // five minutes
        clock.advance(Duration.ofSeconds(10));
        cd.recordFailure("groq");               // would be one minute
        // Still ends five minutes after the 403, not one minute after the blip.
        assertEquals(290, cd.secondsRemaining("groq"));
    }

    @Test
    void aSuccessClearsThePause() {
        ProviderCooldown cd = new ProviderCooldown(new TimeBudget.MoveableClock(T0));
        cd.recordStatus("groq", 403);
        assertTrue(cd.isPaused("groq"));
        cd.recordSuccess("groq");
        assertFalse(cd.isPaused("groq"));
        assertEquals(0, cd.secondsRemaining("groq"));
    }

    @Test
    void oneProvidersPauseDoesNotAffectAnother() {
        ProviderCooldown cd = new ProviderCooldown(new TimeBudget.MoveableClock(T0));
        cd.recordStatus("groq", 403);
        assertTrue(cd.isPaused("groq"));
        assertFalse(cd.isPaused("gemini"));
    }

    @Test
    void otherStatusesDoNotPause() {
        ProviderCooldown cd = new ProviderCooldown(new TimeBudget.MoveableClock(T0));
        cd.recordStatus("gemini", 429);
        cd.recordStatus("gemini", 503);
        cd.recordStatus("gemini", 200);
        assertFalse(cd.isPaused("gemini"), "only 401 and 403 are permanent enough to pause");
    }

    @Test
    void theSnapshotDescribesThePause() {
        ProviderCooldown cd = new ProviderCooldown(new TimeBudget.MoveableClock(T0));
        cd.recordStatus("groq", 403);
        Map<String, Object> snap = cd.snapshot();
        assertTrue(snap.containsKey("groq"));
        @SuppressWarnings("unchecked")
        Map<String, Object> one = (Map<String, Object>) snap.get("groq");
        assertEquals(true, one.get("paused"));
        assertNotNull(one.get("pausedUntil"));
        assertNotNull(one.get("reason"));
    }

    // ------------------------------------------------------- in the service path

    /** Fails with a given status, counting how many times it was asked. */
    private static class StatusProvider implements AiProvider {
        final AtomicInteger calls = new AtomicInteger();
        final int status;
        final String name;

        StatusProvider(String name, int status) {
            this.name = name;
            this.status = status;
        }

        @Override public String name() { return name; }
        @Override public boolean isConfigured() { return true; }

        @Override public Optional<String> generate(String s, String u, double t, int m) {
            calls.incrementAndGet();
            return Optional.empty();
        }

        @Override public Optional<String> generate(String s, String u, double t, int m, int timeoutSeconds) {
            return generate(s, u, t, m);
        }

        @Override public Optional<String> generate(String s, String u, double t, int m,
                                                   int timeoutSeconds, RetryPolicy.Budget budget) {
            calls.incrementAndGet();
            return Optional.empty();
        }

        @Override public void reportFailure(AiFailureRecorder recorder, String operation) {
            recorder.record(operation, "HTTP " + status + ": denied", status);
        }

        @Override public Optional<double[]> embed(String text) { return Optional.empty(); }
    }

    @Test
    void aPausedProviderIsSkippedInstantlyOnTheNextCall() {
        StatusProvider groq = new StatusProvider("groq", 403);
        AiService ai = AiService.forTests(List.of(groq), "groq", "groq", false, 8, 20);

        assertTrue(ai.generateInteractive("s", "u", 0.0, 100).isEmpty());
        assertEquals(1, groq.calls.get(), "the first call tries it");

        // The 403 must now be remembered: the second call does not reach it.
        assertTrue(ai.generateInteractive("s", "u", 0.0, 100).isEmpty());
        assertEquals(1, groq.calls.get(), "a paused provider is skipped without a call");
        assertEquals("AI busy, time budget used", ai.lastInteractiveFailure());
    }

    @Test
    void a403SetsTheLongPauseNotTheShortOne() {
        // Regression: the provider gives up after ONE attempt on a 403 (it is not
        // retryable), and the generic "failed after its retries" pause used to be
        // applied on top of it, cutting five minutes down to sixty seconds.
        StatusProvider groq = new StatusProvider("groq", 403);
        AiService ai = AiService.forTests(List.of(groq), "groq", "groq", false, 8, 20);

        ai.generateInteractive("s", "u", 0.0, 100);

        @SuppressWarnings("unchecked")
        Map<String, Object> one = (Map<String, Object>) ai.cooldownSnapshot().get("groq");
        assertNotNull(one, "a 403 must pause the provider");
        long seconds = ((Number) one.get("secondsRemaining")).longValue();
        assertTrue(seconds > 240, "expected about 300 s for a 403, got " + seconds);
        assertTrue(String.valueOf(one.get("reason")).contains("403"), String.valueOf(one.get("reason")));
    }

    @Test
    void theStatusEndpointSnapshotExposesPauses() {
        StatusProvider groq = new StatusProvider("groq", 403);
        AiService ai = AiService.forTests(List.of(groq), "groq", "groq", false, 8, 20);
        ai.generateInteractive("s", "u", 0.0, 100);

        Map<String, Object> snap = ai.cooldownSnapshot();
        assertTrue(snap.containsKey("groq"), snap.toString());
    }
}
