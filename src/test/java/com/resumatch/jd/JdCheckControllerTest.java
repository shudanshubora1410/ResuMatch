package com.resumatch.jd;

import com.resumatch.auth.AuthService;
import com.resumatch.common.ApiResponse;
import com.resumatch.common.NotAuthenticatedException;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpSession;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * The controller is where the rules the user was promised live: who may call,
 * how short is too short, what a rate-limited answer looks like, and what the
 * edit-and-re-score round trip does. No Spring context - the controller is built
 * by hand, so each rule is checked in isolation.
 */
class JdCheckControllerTest {

    private static final String GOOD_JD = "We are hiring a backend engineer with Java and Spring Boot. "
            + "You will build services, write tests and keep them running in production.";

    // ---------------------------------------------------------------- helpers

    private static HttpSession seekerSession() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("userId", 5L);
        s.setAttribute("role", "SEEKER");
        return s;
    }

    private static HttpSession recruiterSession() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("userId", 9L);
        s.setAttribute("role", "RECRUITER");
        return s;
    }

    /** An AuthService that trusts the session and returns user 5. */
    private static AuthService auth() {
        AuthService a = mock(AuthService.class);
        com.resumatch.user.UserEntity u = new com.resumatch.user.UserEntity();
        u.id = 5L;
        when(a.requireUser(any())).thenReturn(u);
        return a;
    }

    private static AuthService unauthenticatedAuth() {
        AuthService a = mock(AuthService.class);
        when(a.requireUser(any())).thenThrow(new NotAuthenticatedException("Please log in."));
        return a;
    }

    /** A service that records what it was asked and returns a fixed result. */
    private static class RecordingService extends JdCheckService {
        final List<String> calls = new ArrayList<>();
        List<String> lastRequiredOverride;
        List<String> lastBonusOverride;
        boolean lastOverrideWasNull;

        RecordingService() {
            super(null, null, null, null, null, null, new com.resumatch.semantic.SemanticProperties());
        }

        @Override
        public CheckResult check(Long seekerId, String jdText, String title, String company,
                                 List<String> overridesRequired, List<String> overridesBonus) {
            calls.add(jdText);
            this.lastRequiredOverride = overridesRequired;
            this.lastBonusOverride = overridesBonus;
            this.lastOverrideWasNull = overridesRequired == null && overridesBonus == null;
            return new CheckResult(Map.of("companyName", "Acme"),
                    Map.of("parseMethod", overridesRequired == null ? "rules" : "manual",
                            "requiredSkills", List.of("Java")),
                    Map.of("totalScore", 76), 1L);
        }

        @Override
        public List<Map<String, Object>> history(Long seekerId) {
            return List.of(Map.of("title", "Backend Engineer", "score", 76));
        }
    }

    private static Map<String, Object> body(String jdText) {
        return new java.util.LinkedHashMap<>(Map.of("jdText", jdText));
    }

    // ------------------------------------------------------------------ tests

    @Test
    void aLoggedOutVisitorGets401() {
        JdCheckController c = new JdCheckController(new RecordingService(),
                new JdRateLimiter(), unauthenticatedAuth());
        assertThrows(NotAuthenticatedException.class,
                () -> c.check(body(GOOD_JD), new MockHttpSession()));
    }

    @Test
    void aRecruiterGets403() {
        JdCheckController c = new JdCheckController(new RecordingService(),
                new JdRateLimiter(), auth());
        // The role check throws a security exception the global handler maps to 403.
        Exception e = assertThrows(RuntimeException.class,
                () -> c.check(body(GOOD_JD), recruiterSession()));
        assertFalse(e instanceof NotAuthenticatedException,
                "a logged-in recruiter is a permission problem, not a login problem");
    }

    @Test
    void aTooShortDescriptionIs400WithAPlainSentence() {
        RecordingService svc = new RecordingService();
        JdCheckController c = new JdCheckController(svc, new JdRateLimiter(), auth());

        ResponseEntity<ApiResponse<Object>> r = c.handleBadRequest(
                new JdCheckService.BadRequest(JdCheckService.validateJdText("too short")));
        assertEquals(HttpStatus.BAD_REQUEST, r.getStatusCode());
        assertNotNull(r.getBody());
        // Whole sentences, no codes or stack traces.
        assertTrue(r.getBody().message.toLowerCase().contains("at least"),
                r.getBody().message);
        assertTrue(svc.calls.isEmpty(), "a rejected description must not be scored");
    }

    @Test
    void aTooLongDescriptionIsRejectedByValidation() {
        String huge = "a".repeat(JdCheckService.MAX_JD_CHARS + 1);
        String problem = JdCheckService.validateJdText(huge);
        assertNotNull(problem);
        assertTrue(problem.contains(String.valueOf(JdCheckService.MAX_JD_CHARS)), problem);
    }

    @Test
    void theBoundaryLengthsAreAccepted() {
        assertNull(JdCheckService.validateJdText("x".repeat(JdCheckService.MIN_JD_CHARS)));
        assertNull(JdCheckService.validateJdText("x".repeat(JdCheckService.MAX_JD_CHARS)));
        assertNotNull(JdCheckService.validateJdText("x".repeat(JdCheckService.MIN_JD_CHARS - 1)));
    }

    @Test
    void aMissingDescriptionIs400NotA500() {
        JdCheckController c = new JdCheckController(new RecordingService(),
                new JdRateLimiter(), auth());
        String problem = JdCheckService.validateJdText(null);
        assertNotNull(problem);
        ResponseEntity<ApiResponse<Object>> r = c.handleBadRequest(new JdCheckService.BadRequest(problem));
        assertEquals(HttpStatus.BAD_REQUEST, r.getStatusCode());
    }

    @Test
    void theEleventhCheckGets429WithThePromiseSentence() {
        RecordingService svc = new RecordingService();
        JdRateLimiter limiter = new JdRateLimiter();
        JdCheckController c = new JdCheckController(svc, limiter, auth());

        for (int i = 0; i < JdRateLimiter.MAX_PER_WINDOW; i++) {
            ResponseEntity<ApiResponse<Map<String, Object>>> r = c.check(body(GOOD_JD), seekerSession());
            assertEquals(HttpStatus.OK, r.getStatusCode(), "check " + (i + 1));
        }
        ResponseEntity<ApiResponse<Map<String, Object>>> blocked = c.check(body(GOOD_JD), seekerSession());
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, blocked.getStatusCode());
        assertTrue(blocked.getBody().message.contains("10 jobs per hour"),
                blocked.getBody().message);
        assertEquals(JdRateLimiter.MAX_PER_WINDOW, svc.calls.size(),
                "the blocked call must not reach the scorer");
    }

    @Test
    void reScoringWithEditedChipsSkipsParsingAndTheRateLimit() {
        RecordingService svc = new RecordingService();
        JdRateLimiter limiter = new JdRateLimiter();
        JdCheckController c = new JdCheckController(svc, limiter, auth());

        // Use up the whole allowance first.
        for (int i = 0; i < JdRateLimiter.MAX_PER_WINDOW; i++) {
            limiter.tryAcquire(5L);
        }
        assertTrue(limiter.isLimited(5L));

        // An override run still works: it costs nothing to parse.
        Map<String, Object> edit = body(GOOD_JD);
        edit.put("requiredSkills", List.of("Java", "Spring Boot"));
        edit.put("bonusSkills", List.of());
        ResponseEntity<ApiResponse<Map<String, Object>>> r = c.check(edit, seekerSession());

        assertEquals(HttpStatus.OK, r.getStatusCode(),
                "editing chips must not be blocked by the hourly limit");
        assertEquals(List.of("Java", "Spring Boot"), svc.lastRequiredOverride);
        assertEquals(List.of(), svc.lastBonusOverride);
    }

    @Test
    void aNormalCheckPassesNoOverrides() {
        RecordingService svc = new RecordingService();
        JdCheckController c = new JdCheckController(svc, new JdRateLimiter(), auth());
        c.check(body(GOOD_JD), seekerSession());
        assertTrue(svc.lastOverrideWasNull,
                "without an edit the parser must be the one deciding the skills");
    }

    @Test
    void anEmptyOverrideListStillCountsAsAnOverride() {
        RecordingService svc = new RecordingService();
        JdCheckController c = new JdCheckController(svc, new JdRateLimiter(), auth());
        Map<String, Object> edit = body(GOOD_JD);
        edit.put("requiredSkills", List.of());   // every chip removed
        c.check(edit, seekerSession());
        assertEquals(List.of(), svc.lastRequiredOverride,
                "removing every chip is a real request, not an absent one");
    }

    @Test
    void theSuccessPayloadCarriesEverythingThePageDraws() {
        RecordingService svc = new RecordingService();
        JdCheckController c = new JdCheckController(svc, new JdRateLimiter(), auth());
        ResponseEntity<ApiResponse<Map<String, Object>>> r = c.check(body(GOOD_JD), seekerSession());

        assertEquals(HttpStatus.OK, r.getStatusCode());
        Map<String, Object> data = r.getBody().data;
        assertTrue(data.containsKey("display"), "the shared renderer needs display");
        assertTrue(data.containsKey("extracted"), "the chip editor needs extracted");
        assertTrue(data.containsKey("score"), "the score panel needs score");
        // Flat copies for convenience.
        assertEquals(76, data.get("totalScore"));
    }

    @Test
    void historyReturnsTheRecentChecks() {
        JdCheckController c = new JdCheckController(new RecordingService(),
                new JdRateLimiter(), auth());
        ApiResponse<List<Map<String, Object>>> r = c.history(seekerSession());
        assertEquals(1, r.data.size());
        assertEquals("Backend Engineer", r.data.get(0).get("title"));
    }

    @Test
    void historyIsAlsoSeekersOnly() {
        JdCheckController c = new JdCheckController(new RecordingService(),
                new JdRateLimiter(), auth());
        assertThrows(RuntimeException.class, () -> c.history(recruiterSession()));
    }
}
