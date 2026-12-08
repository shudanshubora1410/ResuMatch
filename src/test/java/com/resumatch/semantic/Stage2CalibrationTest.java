package com.resumatch.semantic;

import com.resumatch.resume.ResumeExtractionEntity;
import com.resumatch.ai.AiFailureRecorder;
import com.resumatch.ai.AiProvider;
import com.resumatch.ai.AiService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

import com.resumatch.common.SkillImportance;

/**
 * The Stage-2 half of the calibration sweep: it must pace its chat calls, and
 * every row it does not rescue must say why.
 *
 * <p>This is the shape of a real run: the sweep asked 10 times in a couple of
 * seconds, was answered 503 eight times and 429 once, and reported
 * {@code rescued=false} ten times with no reason. The sweep is driven here
 * through a seam that replaces the database lookups with two short resumes, so
 * the chat, the pacing and the rows are all real code.</p>
 */
class Stage2CalibrationTest {

    /** Long enough for the chunker to make several chunks out of it. */
    private static final String RESUME = """
            Backend engineer, six years of experience building services in Java and Node.js for a payments platform.
            Built and ran the event streaming backbone on Apache Kafka, watching consumer lag around the clock.
            Introduced Docker and Terraform to the deploy pipeline, and moved three services onto it in a quarter.
            Designed the PostgreSQL schema behind the ledger and tuned the slowest queries until they stopped hurting.
            """;

    /** Embeds everything to the same vector so every phrase clears the gate. */
    static final class AllOnesEmbed implements AiProvider {
        int batchCalls;
        final List<Integer> sizes = new ArrayList<>();

        @Override public String name() { return "gemini"; }

        @Override public boolean isConfigured() { return true; }

        @Override public Optional<String> generate(String s, String u, double t, int m) {
            return Optional.empty();
        }

        @Override public Optional<double[]> embed(String text) {
            return Optional.of(new double[]{1.0, 1.0});
        }

        @Override public Optional<List<double[]>> embedBatch(List<String> texts) {
            batchCalls++;
            sizes.add(texts.size());
            List<double[]> out = new ArrayList<>();
            for (int i = 0; i < texts.size(); i++) {
                out.add(new double[]{1.0, 1.0});
            }
            return Optional.of(out);
        }
    }

    /** Chat provider with a scripted answer; records how many times it was asked. */
    static class ScriptedChat implements AiProvider {
        int calls;
        Optional<String> reply = Optional.of("[]");
        int status = 0;

        @Override public String name() { return "gemini"; }

        @Override public boolean isConfigured() { return true; }

        @Override public Optional<String> generate(String s, String u, double t, int m) {
            return generate(s, u, t, m, 0);
        }

        @Override public Optional<String> generate(String s, String u, double t, int m, int timeoutSeconds) {
            calls++;
            return reply;
        }

        @Override public Optional<double[]> embed(String text) {
            return Optional.of(new double[]{1.0, 1.0});
        }

        @Override public void reportFailure(AiFailureRecorder recorder, String operation) {
            if (status > 0 && AiFailureRecorder.chatKey().equals(operation)) {
                recorder.record(operation, "HTTP " + status + ": high demand", status);
            }
        }
    }

    /**
     * The calibration service with the database replaced by two in-memory
     * resumes and a {@link #paced} call log. Only {@code stage2Report} is
     * exercised, so the repositories are never dereferenced.
     */
    static final class Harness extends SemanticCalibrationService {
        final List<String> paced = new ArrayList<>();
        final Map<String, ResumeExtractionEntity> byKey = new LinkedHashMap<>();
        final SemanticProperties p;

        Harness(AiService ai, SemanticProperties props, SemanticMatchService matcher,
                SkillVerifier verifier) {
            super(null, null, null, null, null, null, null, matcher, props, ai, verifier);
            this.p = props;
            for (String key : List.of("priya", "rohan", "aisha")) {
                ResumeExtractionEntity ex = new ResumeExtractionEntity();
                ex.extractedText = RESUME;
                byKey.put(key, ex);
            }
        }

        @Override
        void paceBeforeChat() {
            // Same contract as production - one gap per call - but the wait is
            // recorded instead of slept, so the test measures the policy and not
            // the clock. The production sleep loop is covered by a real test of
            // its own below.
            long gap = Math.max(0L, p.getCalibrationChatGapMs());
            if (gap > 0) {
                paced.add(gap + "ms");
            }
        }

        @Override
        List<SeekerResume> latestSeekerResumes() {
            // Replaces the database walk; byResumeKey (real code) then maps the
            // demo emails to resume keys exactly as production does.
            List<SeekerResume> out = new ArrayList<>();
            for (Map.Entry<String, ResumeExtractionEntity> e : byKey.entrySet()) {
                out.add(new SeekerResume(e.getKey() + "@demo.test", e.getKey(), e.getValue()));
            }
            return out;
        }

        Map<String, Object> run(List<LabelledCase> cases) {
            return stage2Report(cases);
        }
    }

    private static SemanticProperties props() {
        SemanticProperties p = new SemanticProperties();
        p.setCandidateThreshold(0.0);   // every phrase becomes a candidate
        p.setCalibrationChatGapMs(7000);
        p.setFloor(0.77);
        p.setCeil(0.85);
        return p;
    }

    private static Harness harness(ScriptedChat chat, SemanticProperties p) {
        AiService ai = new AiService(List.of(chat), "gemini", "gemini", false);
        SemanticMatchService matcher = new SemanticMatchService(ai, p, new SkillVerifier(ai, p));
        return new Harness(ai, p, matcher, new SkillVerifier(ai, p));
    }

    private static List<SemanticCalibrationService.LabelledCase> twoCases() {
        return List.of(
                new SemanticCalibrationService.LabelledCase("priya", "Kafka", true, "stated"),
                new SemanticCalibrationService.LabelledCase("priya", "Welding", false, "absent"));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Map<String, Object> report) {
        return (List<Map<String, Object>>) report.get("rows");
    }

    // ------------------------------------------------------------- pacing

    @Test
    void everyChatCallIsPacedByTheConfiguredGap() {
        ScriptedChat chat = new ScriptedChat();
        chat.reply = Optional.of("[{\"skill\":\"Kafka\",\"supported\":false},"
                + "{\"skill\":\"Welding\",\"supported\":false}]");
        Harness h = harness(chat, props());

        Map<String, Object> report = h.run(twoCases());

        assertEquals(2, chat.calls, "two candidates, two verification calls in this sweep");
        assertEquals(2, h.paced.size(), "each chat call must be preceded by one gap");
        assertEquals(List.of("7000ms", "7000ms"), h.paced);
        assertEquals(2, report.get("cases"));
    }

    @Test
    void theRealPacingLoopWaitsTheWholeGapInSmallSlices() {
        // The harness above replaces paceBeforeChat; this one exercises the
        // production implementation, with only the sleep recorded.
        List<Long> sleeps = new ArrayList<>();
        SemanticProperties p = props();
        p.setCalibrationChatGapMs(1000);
        AiService ai = new AiService(List.of(new ScriptedChat()), "gemini", "gemini", false);
        SemanticMatchService matcher = new SemanticMatchService(ai, p, new SkillVerifier(ai, p));
        SemanticCalibrationService svc = new SemanticCalibrationService(
                null, null, null, null, null, null, null, matcher, p, ai, new SkillVerifier(ai, p)) {
            @Override
            void sleepMillis(long ms) {
                sleeps.add(ms);
            }
        };

        assertDoesNotThrow(svc::paceBeforeChat);

        assertEquals(1000L, sleeps.stream().mapToLong(Long::longValue).sum(),
                "the whole gap must be waited out, not a single arbitrary nap");
        assertTrue(sleeps.size() >= 4, "sliced, so an interrupt is honoured quickly");
        assertTrue(sleeps.stream().allMatch(ms -> ms <= SemanticCalibrationService.PACING_SLICE_MS));
    }

    @Test
    void aZeroGapDisablesPacingEntirely() {
        ScriptedChat chat = new ScriptedChat();
        chat.reply = Optional.of("[{\"skill\":\"Kafka\",\"supported\":false},"
                + "{\"skill\":\"Welding\",\"supported\":false}]");
        SemanticProperties p = props();
        p.setCalibrationChatGapMs(0);
        Harness h = harness(chat, p);

        h.run(twoCases());

        assertTrue(h.paced.isEmpty(), "tests and keyless runs must not wait");
    }

    @Test
    void aSkillBelowTheGateCostsNoChatCallAndNoWait() {
        ScriptedChat chat = new ScriptedChat();
        SemanticProperties p = props();
        // Above any cosine this fake can produce (1.0), so nothing is a candidate.
        p.setCandidateThreshold(1.5);
        Harness h = harness(chat, p);

        Map<String, Object> report = h.run(twoCases());

        assertEquals(0, chat.calls, "the gate decides before the model is asked");
        assertTrue(h.paced.isEmpty());
        for (Map<String, Object> row : rows(report)) {
            assertNull(row.get("verifyError"),
                    "a skill that never asked the model has no verification error: " + row);
        }
    }

    // ---------------------------------------------------------- verifyError

    @Test
    void aQuoteNotFoundIsNamedInTheRow() {
        ScriptedChat chat = new ScriptedChat();
        chat.reply = Optional.of("[{\"skill\":\"Kafka\",\"supported\":true,"
                + "\"evidence\":\"ran a Kafka cluster on the moon\"}]");
        Harness h = harness(chat, props());

        Map<String, Object> report = h.run(List.of(twoCases().get(0)));

        Map<String, Object> row = rows(report).get(0);
        assertEquals(false, row.get("rescued"));
        assertEquals(SkillVerifier.REASON_QUOTE_NOT_FOUND, row.get("verifyError"));
    }

    @Test
    void aModelSayingNoIsNamedInTheRow() {
        ScriptedChat chat = new ScriptedChat();
        chat.reply = Optional.of("[{\"skill\":\"Kafka\",\"supported\":false}]");
        Harness h = harness(chat, props());

        Map<String, Object> row = rows(h.run(List.of(twoCases().get(0)))).get(0);
        assertEquals(SkillVerifier.REASON_NO_SUPPORT, row.get("verifyError"));
    }

    @Test
    void anHttpErrorIsNamedInTheRowWithItsStatus() {
        // The real-run failure: the chat call gave up with 503 and the row said
        // nothing. It must now say exactly what happened.
        ScriptedChat chat = new ScriptedChat();
        chat.reply = Optional.empty();
        chat.status = 503;
        Harness h = harness(chat, props());

        Map<String, Object> row = rows(h.run(List.of(twoCases().get(0)))).get(0);

        assertEquals(false, row.get("rescued"));
        assertNotNull(row.get("verifyError"));
        assertTrue(String.valueOf(row.get("verifyError")).startsWith("HTTP 503 (chat)"),
                "row reason was: " + row.get("verifyError"));
    }

    @Test
    void unusableJsonIsNamedInTheRow() {
        ScriptedChat chat = new ScriptedChat();
        chat.reply = Optional.of("I would rather not answer in JSON today.");
        Harness h = harness(chat, props());

        Map<String, Object> row = rows(h.run(List.of(twoCases().get(0)))).get(0);
        assertEquals(SkillVerifier.REASON_UNUSABLE_JSON, row.get("verifyError"));
    }

    @Test
    void aRescuedSkillHasEvidenceAndNoError() {
        ScriptedChat chat = new ScriptedChat();
        chat.reply = Optional.of("[{\"skill\":\"Kafka\",\"supported\":true,"
                + "\"evidence\":\"event streaming backbone on Apache Kafka\"}]");
        Harness h = harness(chat, props());

        Map<String, Object> row = rows(h.run(List.of(twoCases().get(0)))).get(0);
        assertEquals(true, row.get("rescued"));
        assertNull(row.get("verifyError"));
        assertTrue(String.valueOf(row.get("evidence")).contains("Kafka"));
    }

    // ------------------------------------------------------- one call per candidate

    @Test
    void productionSendsAllCandidatesInOneChatCall() {
        // Item C: the production path must never spend one call per candidate.
        // Three candidates, exactly one chat call.
        ScriptedChat chat = new ScriptedChat();
        chat.reply = Optional.of("[]");
        SemanticProperties p = props();
        AiService ai = new AiService(List.of(chat), "gemini", "gemini", false);
        SkillVerifier verifier = new SkillVerifier(ai, p);
        SemanticMatchService matcher = new SemanticMatchService(ai, p, verifier);

        matcher.analyse(RESUME, "We need Kafka, Docker and Terraform experience.",
                List.of(new SkillQuery("Kafka", 1.0,
                                SkillImportance.MUST_HAVE),
                        new SkillQuery("Docker", 1.0,
                                SkillImportance.MUST_HAVE),
                        new SkillQuery("Terraform", 1.0,
                                SkillImportance.MUST_HAVE)),
                java.util.Set.of());

        assertEquals(1, chat.calls,
                "three candidates must cost one batched call, not three");
    }
}
