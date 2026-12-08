package com.resumatch.semantic;

import com.resumatch.ai.AiProvider;
import com.resumatch.ai.AiService;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Stage 2 on its own: parsing, the evidence rule, failure behaviour and the
 * cache. No network, no key.
 */
class SkillVerifierTest {

    /** Scriptable chat provider: replies in order, records calls. */
    static class ScriptedChat implements AiProvider {
        final List<Optional<String>> replies = new ArrayList<>();
        final List<String> userPrompts = new ArrayList<>();
        final List<String> usedKeys = new ArrayList<>();
        int calls;
        int lastTimeoutSeconds;

        @Override public String name() { return "gemini"; }

        @Override public boolean isConfigured() { return true; }

        @Override public Optional<String> generate(String s, String u, double t, int m) {
            return generate(s, u, t, m, 0);
        }

        @Override public Optional<String> generate(String s, String u, double t, int m, int timeoutSeconds) {
            calls++;
            userPrompts.add(u);
            lastTimeoutSeconds = timeoutSeconds;
            if (replies.isEmpty()) {
                return Optional.empty();
            }
            return replies.size() == 1 ? replies.get(0) : replies.remove(0);
        }

        @Override public Optional<double[]> embed(String text) {
            return Optional.empty();
        }
    }

    private SemanticProperties props() {
        SemanticProperties p = new SemanticProperties();
        p.setVerifyTimeoutSeconds(20);
        p.setVerifyCacheEntries(10);
        return p;
    }

    private SkillVerifier verifier(ScriptedChat chat, SemanticProperties p) {
        return new SkillVerifier(new AiService(List.of(chat), "gemini", "none", true), p);
    }

    private static SkillVerifier.Candidate candidate(String skill, String excerpt) {
        return new SkillVerifier.Candidate(skill, excerpt, 0.8);
    }

    // ----------------------------------------------------------------- parse

    @Test
    void parsesAPlainJsonArray() {
        SkillVerifier v = verifier(new ScriptedChat(), props());
        List<SkillVerifier.ParsedVerdict> out = v.parse(
                "[{\"skill\":\"Kafka\",\"supported\":true,\"evidence\":\"event pipelines\"}]");
        assertEquals(1, out.size());
        assertEquals("Kafka", out.get(0).skill);
        assertTrue(out.get(0).supported);
        assertEquals("event pipelines", out.get(0).evidence);
    }

    @Test
    void parsesJsonInsideCodeFences() {
        SkillVerifier v = verifier(new ScriptedChat(), props());
        String reply = "Here you go:\n```json\n[{\"skill\":\"Kafka\",\"supported\":true,"
                + "\"evidence\":\"event pipelines\"}]\n```\nHope that helps!";
        List<SkillVerifier.ParsedVerdict> out = v.parse(reply);
        assertEquals(1, out.size());
        assertTrue(out.get(0).supported);
    }

    @Test
    void ignoresExtraFieldsAndUnknownSkills() {
        SkillVerifier v = verifier(new ScriptedChat(), props());
        String reply = "[{\"skill\":\"Kafka\",\"supported\":true,\"evidence\":\"event pipelines\","
                + "\"confidence\":0.92,\"notes\":\"strong\"},"
                + "{\"skill\":\"Quantum Basket Weaving\",\"supported\":true,\"evidence\":\"x\"}]";
        List<SkillVerifier.ParsedVerdict> out = v.parse(reply);
        assertEquals(2, out.size(), "extra fields must not break the parse");
        assertEquals("Kafka", out.get(0).skill);
    }

    @Test
    void toleratesStringBooleans() {
        SkillVerifier v = verifier(new ScriptedChat(), props());
        List<SkillVerifier.ParsedVerdict> out = v.parse(
                "[{\"skill\":\"Kafka\",\"supported\":\"true\",\"evidence\":\"event pipelines\"}]");
        assertEquals(1, out.size());
        assertTrue(out.get(0).supported, "\"true\" from a chatty model still means true");
    }

    @Test
    void badJsonIsAnEmptyParseNotAnException() {
        SkillVerifier v = verifier(new ScriptedChat(), props());
        assertTrue(v.parse("not json at all").isEmpty());
        assertTrue(v.parse("{\"skill\":\"Kafka\"}").isEmpty(), "an object is not the array we asked for");
        assertTrue(v.parse("[{\"skill\":").isEmpty());
        assertTrue(v.parse("").isEmpty());
        assertTrue(v.parse(null).isEmpty());
    }

    @Test
    void entriesWithoutASkillNameAreSkipped() {
        SkillVerifier v = verifier(new ScriptedChat(), props());
        List<SkillVerifier.ParsedVerdict> out = v.parse(
                "[{\"supported\":true,\"evidence\":\"x\"},"
                        + "{\"skill\":\"  \",\"supported\":true},"
                        + "{\"skill\":\"Kafka\",\"supported\":false}]");
        assertEquals(1, out.size());
        assertEquals("Kafka", out.get(0).skill);
    }

    // --------------------------------------------------------------- evidence

    @Test
    void acceptsAVerbatimQuoteCaseInsensitively() {
        String excerpt = "Built Kafka event pipelines with message brokers.";
        SkillVerifier.Prepared p = new SkillVerifier.Prepared(candidate("Kafka", excerpt), excerpt);
        SkillVerifier.Verification v = SkillVerifier.judge(p,
                new SkillVerifier.ParsedVerdict("Kafka", true, "built KAFKA event pipelines"));
        assertTrue(v.supported());
        assertEquals("built KAFKA event pipelines", v.evidence());
    }

    @Test
    void rejectsAHallucinatedQuote() {
        String excerpt = "Built event pipelines with message brokers.";
        SkillVerifier.Prepared p = new SkillVerifier.Prepared(candidate("Kafka", excerpt), excerpt);
        SkillVerifier.Verification v = SkillVerifier.judge(p,
                new SkillVerifier.ParsedVerdict("Kafka", true, "operated a Kafka cluster for a decade"));
        assertFalse(v.supported(), "evidence not in the excerpt must not grant the skill");
        assertNull(v.evidence());
    }

    @Test
    void rejectsSupportedTrueWithEmptyEvidence() {
        String excerpt = "Built event pipelines with message brokers.";
        SkillVerifier.Prepared p = new SkillVerifier.Prepared(candidate("Kafka", excerpt), excerpt);
        assertFalse(SkillVerifier.judge(p, new SkillVerifier.ParsedVerdict("Kafka", true, "")).supported());
        assertFalse(SkillVerifier.judge(p, new SkillVerifier.ParsedVerdict("Kafka", true, null)).supported());
    }

    @Test
    void rejectsTheSkillWhenTheModelSaysFalse() {
        String excerpt = "Plated desserts and managed the pastry section.";
        SkillVerifier.Prepared p = new SkillVerifier.Prepared(candidate("Kafka", excerpt), excerpt);
        SkillVerifier.Verification v = SkillVerifier.judge(p,
                new SkillVerifier.ParsedVerdict("Kafka", false, ""));
        assertFalse(v.supported());
    }

    @Test
    void evidenceIsCappedAt120CharsAtAWordBoundary() {
        String longQuote = "word ".repeat(40).trim();      // 199 chars
        String capped = SkillVerifier.quote(longQuote);
        assertTrue(capped.length() <= SkillVerifier.EVIDENCE_CHARS, capped.length() + " chars");
        assertFalse(capped.endsWith(" "));
        assertFalse(capped.contains("\u2026"), "a quote must stay verbatim - no ellipsis");
        assertTrue(longQuote.startsWith(capped), "the cap must not alter the words");
    }

    @Test
    void excerptsAreContactStrippedAndCappedAt450() {
        String raw = "priya@demo.com +91 90000 00001 " + "experience with streaming pipelines ".repeat(30);
        String ex = SkillVerifier.excerpt(raw);
        assertFalse(ex.contains("@"), ex);
        assertFalse(ex.contains("90000"), ex);
        assertTrue(ex.length() <= SkillVerifier.EXCERPT_CHARS + 1, ex.length() + " chars");
    }

    // -------------------------------------------------------------- failures

    @Test
    void chatUnavailableMeansNothingIsRescued() {
        ScriptedChat chat = new ScriptedChat();
        chat.replies.add(Optional.empty());
        SkillVerifier v = verifier(chat, props());
        Map<String, SkillVerifier.Verification> out =
                v.verify(List.of(candidate("Kafka", "Built event pipelines.")));
        assertTrue(out.isEmpty());
        assertEquals(1, chat.calls);
    }

    @Test
    void unusableReplyMeansNothingIsRescued() {
        ScriptedChat chat = new ScriptedChat();
        chat.replies.add(Optional.of("I think Kafka is probably fine?"));
        SkillVerifier v = verifier(chat, props());
        assertTrue(v.verify(List.of(candidate("Kafka", "Built event pipelines."))).isEmpty());
    }

    @Test
    void verifyTimeoutIsPassedToTheProvider() {
        ScriptedChat chat = new ScriptedChat();
        chat.replies.add(Optional.of("[]"));
        SemanticProperties p = props();
        p.setVerifyTimeoutSeconds(20);
        verifier(chat, p).verify(List.of(candidate("Kafka", "Built event pipelines.")));
        assertEquals(20, chat.lastTimeoutSeconds, "verification uses its own timeout, not the chat default");
    }

    // ----------------------------------------------------------------- cache

    @Test
    void sameSkillAndExcerptUsesTheCacheInsteadOfASecondCall() {
        ScriptedChat chat = new ScriptedChat();
        chat.replies.add(Optional.of("[{\"skill\":\"Kafka\",\"supported\":true,"
                + "\"evidence\":\"event pipelines\"}]"));
        SkillVerifier v = verifier(chat, props());

        Map<String, SkillVerifier.Verification> first =
                v.verify(List.of(candidate("Kafka", "Built event pipelines with brokers.")));
        assertTrue(first.get("Kafka").supported());
        assertEquals(1, chat.calls);

        Map<String, SkillVerifier.Verification> second =
                v.verify(List.of(candidate("Kafka", "Built event pipelines with brokers.")));
        assertTrue(second.get("Kafka").supported(), "a cache hit must return the same verdict");
        assertEquals(1, chat.calls, "a What-if rerun must not spend chat quota");
        assertEquals(1, v.chatCallCount(), "cache hits are not chat calls");
    }

    @Test
    void differentExcerptIsANewCall() {
        ScriptedChat chat = new ScriptedChat();
        chat.replies.add(Optional.of("[]"));
        chat.replies.add(Optional.of("[]"));
        SkillVerifier v = verifier(chat, props());
        v.verify(List.of(candidate("Kafka", "Built event pipelines with brokers.")));
        v.verify(List.of(candidate("Kafka", "Plated desserts and stocked the pastry fridge.")));
        assertEquals(2, chat.calls);
    }

    @Test
    void oneCallCarriesEveryCandidate() {
        ScriptedChat chat = new ScriptedChat();
        chat.replies.add(Optional.of("[]"));
        SkillVerifier v = verifier(chat, props());
        v.verify(List.of(
                candidate("Kafka", "Built event pipelines."),
                candidate("Redis", "Cached sessions for 5k req/s."),
                candidate("Docker", "Introduced containers to the deploy pipeline.")));
        assertEquals(1, chat.calls, "one batched prompt, not one call per candidate");
        assertEquals(1, v.chatCallCount());
    }

    @Test
    void cacheKeyDependsOnSkillAndExcerptOnly() {
        String a = SkillVerifier.cacheKey("Kafka", "Built event pipelines.");
        String b = SkillVerifier.cacheKey("kafka ", "Built event pipelines. ");
        String c = SkillVerifier.cacheKey("Kafka", "Different excerpt.");
        assertEquals(a, b, "skill case and outer whitespace must not matter");
        assertNotEquals(a, c);
        assertEquals(64, a.length(), "SHA-256 hex");
    }

    @Test
    void unknownSkillInTheReplyIsIgnored() {
        ScriptedChat chat = new ScriptedChat();
        chat.replies.add(Optional.of("[{\"skill\":\"Welding\",\"supported\":true,"
                + "\"evidence\":\"Built event pipelines\"}]"));
        SkillVerifier v = verifier(chat, props());
        Map<String, SkillVerifier.Verification> out =
                v.verify(List.of(candidate("Kafka", "Built event pipelines.")));
        assertTrue(out.isEmpty(), "a skill we never sent must not appear in the result");
    }

    @Test
    void providerExceptionsAreContained() {
        AiProvider throwing = new AiProvider() {
            @Override public String name() { return "gemini"; }
            @Override public boolean isConfigured() { return true; }
            @Override public Optional<String> generate(String s, String u, double t, int m) {
                throw new IllegalStateException("boom");
            }
            @Override public Optional<double[]> embed(String text) { return Optional.empty(); }
        };
        SkillVerifier v = new SkillVerifier(
                new AiService(List.of(throwing), "gemini", "none", true), props());
        Map<String, SkillVerifier.Verification> out =
                v.verify(List.of(candidate("Kafka", "Built event pipelines.")));
        assertTrue(out.isEmpty(), "a throwing provider must not break scoring");
    }

    @Test
    void blankAndNullCandidatesAreSkipped() {
        ScriptedChat chat = new ScriptedChat();
        chat.replies.add(Optional.of("[]"));
        SkillVerifier v = verifier(chat, props());
        List<SkillVerifier.Candidate> list = new ArrayList<>();
        list.add(null);
        list.add(candidate(null, "x"));
        list.add(candidate("  ", "x"));
        list.add(candidate("Kafka", null));
        v.verify(list);
        assertEquals(0, chat.calls, "nothing usable -> no call at all");
    }

    @Test
    void duplicateSkillInOneBatchIsSentOnce() {
        ScriptedChat chat = new ScriptedChat();
        chat.replies.add(Optional.of("[]"));
        SkillVerifier v = verifier(chat, props());
        v.verify(List.of(candidate("Kafka", "Built event pipelines."),
                candidate("kafka", "Built event pipelines.")));
        String prompt = chat.userPrompts.get(0);
        assertEquals(1, countOccurrences(prompt, "skill: Kafka") + countOccurrences(prompt, "skill: kafka"));
    }

    private static int countOccurrences(String haystack, String needle) {
        int n = 0;
        int at = 0;
        while ((at = haystack.indexOf(needle, at)) >= 0) {
            n++;
            at += needle.length();
        }
        return n;
    }

    // ------------------------------------------------------- why, not just "no"

    @Test
    void aModelThatSaysNoExplainsItself() {
        ScriptedChat chat = new ScriptedChat();
        chat.replies.add(Optional.of("[{\"skill\":\"Kafka\",\"supported\":false}]"));
        SkillVerifier v = verifier(chat, props());

        SkillVerifier.Verification out = v
                .verify(List.of(candidate("Kafka", "Built event pipelines.")))
                .get("Kafka");

        assertNotNull(out);
        assertFalse(out.supported());
        assertEquals(SkillVerifier.REASON_NO_SUPPORT, out.reason());
        assertTrue(out.rejected());
    }

    @Test
    void anInventedQuoteSaysQuoteNotFound() {
        ScriptedChat chat = new ScriptedChat();
        chat.replies.add(Optional.of("[{\"skill\":\"Kafka\",\"supported\":true,"
                + "\"evidence\":\"operated a Kafka cluster on Mars\"}]"));
        SkillVerifier v = verifier(chat, props());

        SkillVerifier.Verification out = v
                .verify(List.of(candidate("Kafka", "Built event pipelines.")))
                .get("Kafka");

        assertNotNull(out);
        assertEquals(SkillVerifier.REASON_QUOTE_NOT_FOUND, out.reason(),
                "the model's quote is not in the text it was shown");
    }

    @Test
    void supportWithoutEvidenceSaysNoEvidenceQuoted() {
        ScriptedChat chat = new ScriptedChat();
        chat.replies.add(Optional.of("[{\"skill\":\"Kafka\",\"supported\":true,\"evidence\":\"\"}]"));
        SkillVerifier v = verifier(chat, props());

        assertEquals(SkillVerifier.REASON_NO_EVIDENCE,
                v.verify(List.of(candidate("Kafka", "Built event pipelines."))).get("Kafka").reason());
    }

    @Test
    void anAcceptedSkillHasNoReason() {
        ScriptedChat chat = new ScriptedChat();
        chat.replies.add(Optional.of("[{\"skill\":\"Kafka\",\"supported\":true,"
                + "\"evidence\":\"Built event pipelines\"}]"));
        SkillVerifier v = verifier(chat, props());

        SkillVerifier.Verification out = v
                .verify(List.of(candidate("Kafka", "Built event pipelines."))).get("Kafka");

        assertTrue(out.supported());
        assertNull(out.reason(), "a reason on a successful verdict would read as a warning");
    }

    @Test
    void aFailedChatCallExplainsTheBatch() {
        ScriptedChat chat = new ScriptedChat();
        chat.replies.add(Optional.empty());
        SkillVerifier v = verifier(chat, props());

        assertTrue(v.verify(List.of(candidate("Kafka", "Built event pipelines."))).isEmpty());
        assertNotNull(v.lastBatchReason(),
                "0 of 10 rescued with no reason was the exact failure of the real run");
        assertEquals("chat call failed", v.lastBatchReason(),
                "with no provider reason recorded, say that the call failed - not nothing");
    }

    @Test
    void aProviderStatusIsCarriedIntoTheBatchReason() {
        // This is the real-run shape: the provider gave up with HTTP 503, so the
        // row must say "HTTP 503 (chat)" rather than "0 rescued".
        ScriptedChat chat = new ScriptedChat() {
            @Override
            public void reportFailure(com.resumatch.ai.AiFailureRecorder recorder, String operation) {
                if (com.resumatch.ai.AiFailureRecorder.chatKey().equals(operation)) {
                    recorder.record(operation, "HTTP 503: high demand", 503);
                }
            }
        };
        chat.replies.add(Optional.empty());
        SkillVerifier v = verifier(chat, props());

        assertTrue(v.verify(List.of(candidate("Kafka", "Built event pipelines."))).isEmpty());
        assertEquals("HTTP 503 (chat): high demand", v.lastBatchReason());
    }

    @Test
    void unusableJsonNamesItself() {
        ScriptedChat chat = new ScriptedChat();
        chat.replies.add(Optional.of("I think Kafka is probably fine?"));
        SkillVerifier v = verifier(chat, props());

        assertTrue(v.verify(List.of(candidate("Kafka", "Built event pipelines."))).isEmpty());
        assertEquals(SkillVerifier.REASON_UNUSABLE_JSON, v.lastBatchReason());
    }

    @Test
    void noChatProviderNamesItself() {
        // No provider is configured at all - that is the state the reason is for.
        SkillVerifier v = new SkillVerifier(new AiService(List.of(), "none", "none", true), props());

        assertTrue(v.verify(List.of(candidate("Kafka", "Built event pipelines."))).isEmpty());
        assertEquals(SkillVerifier.REASON_NO_CHAT, v.lastBatchReason());
    }

    @Test
    void aSuccessfulBatchClearsTheStaleReason() {
        ScriptedChat chat = new ScriptedChat();
        chat.replies.add(Optional.of("garbage"));
        SkillVerifier v = verifier(chat, props());
        v.verify(List.of(candidate("Kafka", "Built event pipelines.")));
        assertEquals(SkillVerifier.REASON_UNUSABLE_JSON, v.lastBatchReason());

        // A different excerpt, so the per-(skill, excerpt) cache does not answer
        // for the second call; the batch reason must still be cleared. The script
        // is replaced wholesale because the fake keeps its last reply in place.
        chat.replies.clear();
        chat.replies.add(Optional.of("[{\"skill\":\"Kafka\",\"supported\":true,"
                + "\"evidence\":\"Built event pipelines\"}]"));
        v.verify(List.of(candidate("Kafka", "Built event pipelines for the ledger team.")));
        assertNull(v.lastBatchReason(), "an old failure must not be reported as the new outcome");
    }
}
