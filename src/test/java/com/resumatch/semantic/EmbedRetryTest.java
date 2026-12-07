package com.resumatch.semantic;

import com.resumatch.ai.AiFailureRecorder;
import com.resumatch.ai.AiProvider;
import com.resumatch.ai.AiService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The 429 path, offline. The provider here fails on cue and reports the same
 * "HTTP 429" reason the real Gemini provider reports, so the retry decision is
 * exercised exactly as it would be in production.
 */
class EmbedRetryTest {

    /** Fails the first {@code failures} batch calls with a given status, then succeeds. */
    static final class FlakyEmbed implements AiProvider {
        final List<Integer> statuses = new ArrayList<>();
        int calls;
        final StringBuilder log = new StringBuilder();

        @Override public String name() { return "gemini"; }

        @Override public boolean isConfigured() { return true; }

        @Override public Optional<String> generate(String s, String u, double t, int m) {
            return Optional.empty();
        }

        @Override public Optional<double[]> embed(String text) {
            return Optional.of(new double[]{1.0, 0.0});
        }

        @Override public Optional<List<double[]>> embedBatch(List<String> texts) {
            calls++;
            int planned = statuses.isEmpty() ? 200 : statuses.remove(0);
            if (planned == 200) {
                List<double[]> out = new ArrayList<>();
                for (int i = 0; i < texts.size(); i++) {
                    out.add(new double[]{1.0, 0.0});
                }
                return Optional.of(out);
            }
            lastStatus = planned;
            lastReason = "HTTP " + planned + ": rate limited";
            return Optional.empty();
        }

        int lastStatus;
        String lastReason;

        @Override public void reportFailure(AiFailureRecorder recorder, String operation) {
            if (lastReason != null && AiFailureRecorder.embedKey().equals(operation)) {
                recorder.record(operation, lastReason, lastStatus);
            }
        }
    }

    /**
     * Calibration service with the sleep hook neutralised and a call log. Only
     * the retrying embed path is exercised here, so every repository is null.
     */
    static final class NoSleepCalibration extends SemanticCalibrationService {
        final List<Long> sleeps = new ArrayList<>();
        final SemanticMatchService matcher;

        NoSleepCalibration(AiService ai, SemanticProperties props, SemanticMatchService matcher) {
            super(null, null, null, null, null, null, null, null, props, ai, null);
            this.matcher = matcher;
        }

        @Override
        Optional<List<double[]>> embed(List<String> texts) {
            return matcher.embedBatch(texts);
        }

        @Override
        void sleepMillis(long ms) {
            sleeps.add(ms);
        }
    }

    private static AiService ai(FlakyEmbed fake) {
        return new AiService(List.of(fake), "none", "gemini", true);
    }

    private static NoSleepCalibration calibration(FlakyEmbed fake) {
        SemanticProperties props = new SemanticProperties();
        props.setRetryBaseMs(10);
        AiService ai = ai(fake);
        // embedWithRetry delegates to the matcher's cached batch call, exactly
        // as production does; a verifier is not needed for that path.
        SemanticMatchService matcher = new SemanticMatchService(ai, props, new SkillVerifier(ai, props));
        return new NoSleepCalibration(ai, props, matcher);
    }

    @Test
    void one429IsRetriedAndThenSucceeds() {
        FlakyEmbed fake = new FlakyEmbed();
        fake.statuses.add(429);
        NoSleepCalibration svc = calibration(fake);

        Optional<List<double[]>> out = svc.embedWithRetry(List.of("one text", "another text"));

        assertTrue(out.isPresent(), "the retry must recover");
        assertEquals(2, out.get().size());
        assertEquals(2, fake.calls);
        assertEquals(1, svc.sleeps.size(), "exactly one backoff");
        assertEquals(10L, svc.sleeps.get(0), "first backoff is retry-base-ms");
    }

    @Test
    void persistent429sGiveUpAfterThreeTries() {
        FlakyEmbed fake = new FlakyEmbed();
        fake.statuses.addAll(List.of(429, 429, 429, 429));
        NoSleepCalibration svc = calibration(fake);

        Optional<List<double[]>> out = svc.embedWithRetry(List.of("text"));

        assertTrue(out.isEmpty());
        assertEquals(3, fake.calls, "max three tries, then stop");
        assertEquals(2, svc.sleeps.size(), "a wait between tries, not after the last one");
        assertEquals(10L, svc.sleeps.get(0));
        assertEquals(20L, svc.sleeps.get(1), "backoff doubles");
        assertTrue(svc.embedFailureReason().contains("HTTP 429"), svc.embedFailureReason());
    }

    @Test
    void aNonRetryableStatusFailsImmediatelyWithItsRealReason() {
        FlakyEmbed fake = new FlakyEmbed();
        fake.statuses.add(400);
        NoSleepCalibration svc = calibration(fake);

        Optional<List<double[]>> out = svc.embedWithRetry(List.of("text"));

        assertTrue(out.isEmpty());
        assertEquals(1, fake.calls, "400 is not transient - no retries");
        assertTrue(svc.sleeps.isEmpty());
        String reason = svc.embedFailureReason();
        assertTrue(reason.contains("HTTP 400"), reason);
        assertFalse(reason.contains("embed-failed"), "the old useless reason must be gone");
    }

    @Test
    void retryAfterHeaderIsHonoured() {
        assertEquals(5000L, SemanticCalibrationService.retryAfterMillis("HTTP 429: Retry-After: 5", 10L));
        assertEquals(5000L, SemanticCalibrationService.retryAfterMillis("HTTP 429 retry-after 5s", 10L));
        assertEquals(10L, SemanticCalibrationService.retryAfterMillis("HTTP 429: quota exceeded", 10L));
        assertEquals(10L, SemanticCalibrationService.retryAfterMillis(null, 10L));
    }

    @Test
    void retryAfterIsCapped() {
        assertEquals(60_000L,
                SemanticCalibrationService.retryAfterMillis("HTTP 429: Retry-After: 9999", 10L),
                "a provider must not be able to park the request for hours");
    }

    @Test
    void failuresAreClassifiedByOperation() {
        AiFailureRecorder recorder = new AiFailureRecorder();
        recorder.record(AiFailureRecorder.embedKey(), AiFailureRecorder.http(429, "slow down"), 429);
        recorder.record(AiFailureRecorder.chatKey(), "HttpTimeoutException", 0);

        assertEquals("HTTP 429 (embed): slow down", recorder.describe(AiFailureRecorder.embedKey()));
        assertEquals("HttpTimeoutException (chat)", recorder.describe(AiFailureRecorder.chatKey()));
        assertNull(recorder.describe("nope"));

        recorder.clear(AiFailureRecorder.embedKey());
        assertNull(recorder.describe(AiFailureRecorder.embedKey()));
        assertEquals("HttpTimeoutException (chat)", recorder.describe(AiFailureRecorder.chatKey()),
                "clearing one slot must not touch the other");
    }

    @Test
    void statusIsParsedBackOutOfAReason() {
        assertEquals(429, AiFailureRecorder.statusOf("HTTP 429: rate limited"));
        assertEquals(413, AiFailureRecorder.statusOf("http 413 too large"));
        assertEquals(0, AiFailureRecorder.statusOf("Connection refused"));
        assertEquals(0, AiFailureRecorder.statusOf(null));
    }

    @Test
    void anExhaustedQuotaAbortsTheRestOfTheSweepInsteadOfRetryingEveryPair() {
        FlakyEmbed fake = new FlakyEmbed();
        fake.statuses.addAll(List.of(429, 429, 429, 429, 429, 429, 429, 429, 429));
        NoSleepCalibration svc = calibration(fake);

        assertTrue(svc.embedWithRetry(List.of("first")).isEmpty());
        int afterFirst = fake.calls;
        assertTrue(svc.embedWithRetry(List.of("second")).isEmpty());
        assertTrue(svc.embedWithRetry(List.of("third")).isEmpty());

        assertEquals(3, afterFirst, "three tries on the first slice");
        assertEquals(afterFirst, fake.calls, "the sweep must not keep burning quota after that");
        assertTrue(svc.embedFailureReason().contains("HTTP 429"), svc.embedFailureReason());
    }
}
