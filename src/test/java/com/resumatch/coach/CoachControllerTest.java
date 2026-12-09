package com.resumatch.coach;

import com.resumatch.auth.AuthService;
import com.resumatch.common.ApiResponse;
import com.resumatch.common.NotAuthenticatedException;
import com.resumatch.common.SlidingWindowRateLimiter;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpSession;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * The rules the endpoint promises: who may call, what a rate-limited answer looks
 * like, that another seeker's application is a 404, that a rejected request costs
 * no quota, and that an AI problem is still a 200.
 */
class CoachControllerTest {

    private static final Long ME = 5L;

    // ---------------------------------------------------------------- helpers

    private static HttpSession seekerSession() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("userId", ME);
        s.setAttribute("role", "SEEKER");
        return s;
    }

    private static AuthService auth() {
        AuthService a = mock(AuthService.class);
        com.resumatch.user.UserEntity u = new com.resumatch.user.UserEntity();
        u.id = ME;
        when(a.requireUser(any())).thenReturn(u);
        return a;
    }

    private static AuthService unauthenticated() {
        AuthService a = mock(AuthService.class);
        when(a.requireUser(any())).thenThrow(new NotAuthenticatedException("Please log in."));
        return a;
    }

    /** A service that answers immediately and counts its calls. */
    private static class StubService extends CoachService {
        int calls = 0;
        CoachResult answer = new CoachResult();

        StubService() {
            super(null, null, null, null, null, RuleCoach.withoutDictionary(), null, new CoachCache());
        }

        @Override
        public Prepared prepare(Long seekerId, String applicationId, String targetMode, String jdText) {
            return new Prepared(null, Target.general(), null);
        }

        @Override
        public CoachResult coach(Prepared prepared) {
            calls++;
            return answer;
        }
    }

    /** A service that refuses, to prove validation happens before any quota is spent. */
    private static class RefusingService extends StubService {
        final RuntimeException failure;

        RefusingService(RuntimeException failure) {
            this.failure = failure;
        }

        @Override
        public Prepared prepare(Long seekerId, String applicationId, String targetMode, String jdText) {
            throw failure;
        }
    }

    // ------------------------------------------------------------------ tests

    @Test
    void aLoggedOutVisitorGets401() {
        CoachController c = new CoachController(new StubService(),
                new SlidingWindowRateLimiter(), unauthenticated());
        assertThrows(NotAuthenticatedException.class,
                () -> c.coach(Map.of(), new MockHttpSession()));
    }

    @Test
    void aRecruiterGets403() {
        CoachController c = new CoachController(new StubService(),
                new SlidingWindowRateLimiter(), auth());
        HttpSession recruiter = new MockHttpSession();
        recruiter.setAttribute("userId", 9L);
        recruiter.setAttribute("role", "RECRUITER");
        RuntimeException e = assertThrows(RuntimeException.class, () -> c.coach(Map.of(), recruiter));
        assertFalse(e instanceof NotAuthenticatedException,
                "a logged-in recruiter is a permission problem, not a login problem");
    }

    @Test
    void theSeventhRunInAnHourIs429() {
        StubService svc = new StubService();
        CoachController c = CoachController.forTests(svc, new SlidingWindowRateLimiter(), auth(), 6);
        HttpSession s = seekerSession();
        for (int i = 1; i <= 6; i++) {
            ResponseEntity<ApiResponse<Map<String, Object>>> r = c.coach(Map.of(), s);
            assertEquals(HttpStatus.OK, r.getStatusCode(), "run " + i + " should be allowed");
        }
        ResponseEntity<ApiResponse<Map<String, Object>>> seventh = c.coach(Map.of(), s);
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, seventh.getStatusCode());
        assertFalse(seventh.getBody().success);
        assertTrue(seventh.getBody().message.contains("6 times an hour"),
                "the message must say the real limit: " + seventh.getBody().message);
        assertTrue(seventh.getBody().message.contains("Try again"),
                "and say what to do next: " + seventh.getBody().message);
        assertEquals(6, svc.calls, "the seventh run must not reach the coach at all");
    }

    @Test
    void aRejectedRequestDoesNotSpendAQuotaSlot() {
        // Every attempt fails validation. None of them may consume one of the six
        // runs, so a seeker fixing a typo is not locked out for an hour.
        RefusingService svc = new RefusingService(new CoachService.BadRequest("Paste more text."));
        CoachController c = CoachController.forTests(svc, new SlidingWindowRateLimiter(), auth(), 6);
        HttpSession s = seekerSession();
        for (int i = 0; i < 10; i++) {
            assertThrows(CoachService.BadRequest.class, () -> c.coach(Map.of(), s));
        }
        // Now a valid request must still be allowed.
        StubService ok = new StubService();
        CoachController c2 = CoachController.forTests(ok, new SlidingWindowRateLimiter(), auth(), 6);
        assertEquals(HttpStatus.OK, c2.coach(Map.of(), s).getStatusCode());
    }

    @Test
    void aBadRequestIs400WithThePlainSentence() {
        CoachService.BadRequest boom = new CoachService.BadRequest("Upload your resume first.");
        CoachController c = new CoachController(new StubService(),
                new SlidingWindowRateLimiter(), auth());
        ResponseEntity<ApiResponse<Object>> r = c.handleBadRequest(boom);
        assertEquals(HttpStatus.BAD_REQUEST, r.getStatusCode());
        assertEquals("Upload your resume first.", r.getBody().message);
    }

    @Test
    void anotherSeekersApplicationIs404() {
        CoachService.NotFound nope = new CoachService.NotFound("That application was not found.");
        CoachController c = new CoachController(new StubService(),
                new SlidingWindowRateLimiter(), auth());
        ResponseEntity<ApiResponse<Object>> r = c.handleNotFound(nope);
        assertEquals(HttpStatus.NOT_FOUND, r.getStatusCode());
        assertEquals("That application was not found.", r.getBody().message);
    }

    @Test
    void anAiProblemIsA200WithTheRulesAnswerAndANote() {
        StubService svc = new StubService();
        CoachResult rules = new CoachResult();
        rules.source = CoachResult.SOURCE_RULES;
        rules.note = "AI tips are busy right now, showing quick checks.";
        rules.summary = "A short resume.";
        rules.fixes.add(new CoachResult.Fix("Format", "No phone number was found.",
                "Add one.", "medium"));
        svc.answer = rules;

        CoachController c = CoachController.forTests(svc, new SlidingWindowRateLimiter(), auth(), 6);
        ResponseEntity<ApiResponse<Map<String, Object>>> r = c.coach(Map.of(), seekerSession());

        assertEquals(HttpStatus.OK, r.getStatusCode(), "an AI problem must never be a 5xx");
        Map<String, Object> body = r.getBody().data;
        assertEquals("rules", body.get("source"));
        assertNotNull(body.get("note"));
        assertTrue(body.containsKey("fixes"));
        assertTrue(body.containsKey("bulletRewrites"));
    }

    @Test
    void aSuccessfulRunShowsTheAiBadgeAndNoNote() {
        StubService svc = new StubService();
        CoachResult ai = new CoachResult();
        ai.source = CoachResult.SOURCE_AI;
        ai.summary = "Good resume.";
        svc.answer = ai;

        CoachController c = CoachController.forTests(svc, new SlidingWindowRateLimiter(), auth(), 6);
        Map<String, Object> body = c.coach(Map.of(), seekerSession()).getBody().data;
        assertEquals("ai", body.get("source"));
        assertNull(body.get("note"));
    }

    @Test
    void aRunReportsHowManyAreLeft() {
        StubService svc = new StubService();
        CoachController c = CoachController.forTests(svc, new SlidingWindowRateLimiter(), auth(), 6);
        HttpSession s = seekerSession();
        Map<String, Object> first = c.coach(Map.of(), s).getBody().data;
        assertEquals(6, first.get("runsPerHour"));
        assertEquals(5, first.get("runsLeft"));
    }

    @Test
    void limitsAreServedNotHardCodedInThePage() {
        // The service needs a JdCheckService to answer, because the pasted-target
        // cap is that class's cap rather than a second number that could drift.
        com.resumatch.jd.JdCheckService jd = mock(com.resumatch.jd.JdCheckService.class);
        when(jd.maxJdChars()).thenReturn(8000);
        CoachService svc = new CoachService(jd, null, null, null, null,
                RuleCoach.withoutDictionary(), null, new CoachCache());
        CoachController c = CoachController.forTests(svc, new SlidingWindowRateLimiter(), auth(), 6);
        Map<String, Object> limits = c.limits().data;
        assertEquals(6, limits.get("runsPerHour"));
        assertEquals(8000, limits.get("maxJdChars"), "the pasted cap is Check a job's cap");
        assertTrue(limits.containsKey("maxResumeChars"));
    }

    @Test
    void anUnexpectedFailureInsideTheCoachIsStillA200() {
        // A bug in our own code must not show the seeker a stack trace either.
        CoachService broken = new StubService() {
            @Override
            public CoachResult coach(Prepared prepared) {
                throw new IllegalStateException("boom");
            }
        };
        CoachController c = CoachController.forTests(broken, new SlidingWindowRateLimiter(), auth(), 6);
        ResponseEntity<ApiResponse<Map<String, Object>>> r = c.coach(Map.of(), seekerSession());
        assertEquals(HttpStatus.OK, r.getStatusCode());
        assertEquals("rules", r.getBody().data.get("source"));
        assertNotNull(r.getBody().data.get("note"));
    }

    @Test
    void theResponseBodyHasExactlyThePromisedFields() {
        StubService svc = new StubService();
        CoachResult full = new CoachResult();
        full.source = CoachResult.SOURCE_AI;
        full.summary = "Hello.";
        full.strengths = List.of("A strength.");
        full.fixes.add(new CoachResult.Fix("Skills", "Issue.", "Suggestion.", "high"));
        full.rewrites.add(new CoachResult.Rewrite("Original.", "Improved.", "Because."));
        full.missingKeywords = List.of("Kafka");
        full.resumeFileName = "Backend focus v1.txt";
        full.targetTitle = "Backend Engineer";
        svc.answer = full;

        CoachController c = CoachController.forTests(svc, new SlidingWindowRateLimiter(), auth(), 6);
        Map<String, Object> body = c.coach(new LinkedHashMap<>(), seekerSession()).getBody().data;
        for (String key : List.of("source", "summary", "strengths", "fixes", "bulletRewrites",
                "missingKeywords", "resumeFileName", "targetTitle", "generatedAt")) {
            assertTrue(body.containsKey(key), "missing field: " + key);
        }
        assertEquals(CoachResult.KEYWORD_NOTE, body.get("missingKeywordsNote"));
    }
}
