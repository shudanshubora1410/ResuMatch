package com.resumatch.coach;

import com.resumatch.auth.AuthService;
import com.resumatch.common.ApiResponse;
import com.resumatch.common.AuthContext;
import com.resumatch.common.SlidingWindowRateLimiter;
import com.resumatch.user.UserEntity;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The resume coach's three endpoints, seeker-only, answering in the same envelope
 * as the rest of the API.
 *
 * <p>Two promises made here that are easy to lose elsewhere:</p>
 * <ul>
 *   <li><b>An AI problem is never a 5xx.</b> A timeout, a missing key or a reply
 *       full of nonsense comes back as 200 with {@code source="rules"} and one
 *       friendly sentence. A seeker should not be told the server broke because
 *       a free-tier model was busy.</li>
 *   <li><b>A rejected request consumes no quota.</b> The rate limiter is asked
 *       only after the resume and the target have been resolved, so a typo in a
 *       pasted description does not spend one of six runs.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/seeker")
public class CoachController {

    /** The action name the shared limiter files coach runs under. */
    static final String RATE_ACTION = "coach";

    private final CoachService coachService;
    private final SlidingWindowRateLimiter rateLimiter;
    private final AuthService authService;
    /** Runs allowed per seeker per hour; set from configuration before the first request. */
    private int runsPerHour = CoachService.MAX_RUNS_DEFAULT;

    @org.springframework.beans.factory.annotation.Autowired
    public CoachController(CoachService coachService,
                           SlidingWindowRateLimiter rateLimiter,
                           AuthService authService) {
        this.coachService = coachService;
        this.rateLimiter = rateLimiter;
        this.authService = authService;
    }

    /** The configured limit. Setter injection keeps exactly one constructor for Spring. */
    @Value("${resumatch.coach.max-runs-per-hour:6}")
    void setRunsPerHour(int runsPerHour) {
        this.runsPerHour = Math.max(1, runsPerHour);
    }

    /** Visible for tests: same wiring with an explicit limit. */
    public static CoachController forTests(CoachService coachService,
                                           SlidingWindowRateLimiter rateLimiter,
                                           AuthService authService, int runsPerHour) {
        CoachController c = new CoachController(coachService, rateLimiter, authService);
        c.setRunsPerHour(runsPerHour);
        return c;
    }

    @PostMapping("/coach")
    public ResponseEntity<ApiResponse<Map<String, Object>>> coach(
            @RequestBody(required = false) Map<String, Object> body, HttpSession session) {
        // 401 before 403: the page shows those two differently.
        UserEntity u = authService.requireUser(session);
        AuthContext.requireRole(session, "SEEKER");

        Map<String, Object> safe = body == null ? Map.of() : body;
        String applicationId = stringOrNull(safe.get("applicationId"));
        String targetMode = stringOrNull(safe.get("target"));
        String jdText = stringOrNull(safe.get("jdText"));

        // Validate everything that can be validated before spending a run: the
        // resume must exist, the application must be theirs, the pasted text
        // must fit the same rules "Check a job" applies.
        CoachService.Prepared prepared = coachService.prepare(u.id, applicationId, targetMode, jdText);

        if (!rateLimiter.tryAcquire(RATE_ACTION, u.id, runsPerHour)) {
            long wait = rateLimiter.secondsUntilFree(RATE_ACTION, u.id, runsPerHour);
            String when = wait >= 60 ? (wait / 60) + " minute" + (wait / 60 == 1 ? "" : "s")
                    : "less than a minute";
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(ApiResponse.error("You can run the coach " + runsPerHour
                            + " times an hour. Try again in " + when + "."));
        }

        CoachResult result;
        try {
            result = coachService.coach(prepared);
        } catch (RuntimeException e) {
            // The rule coach alone cannot fail, so getting here is a bug rather
            // than an AI problem. Log it, and answer with something honest.
            org.slf4j.LoggerFactory.getLogger(CoachController.class)
                    .error("coach: run failed", e);
            return ResponseEntity.ok(ApiResponse.ok(
                    "Your resume was read, but the tips could not be put together.",
                    errorBody()));
        }

        Map<String, Object> out = result.toMap();
        out.put("runsPerHour", runsPerHour);
        out.put("runsLeft", Math.max(0,
                runsPerHour - rateLimiter.countInWindow(RATE_ACTION, u.id)));
        return ResponseEntity.ok(ApiResponse.ok("Coaching ready", out));
    }

    /** The form's limits: character caps and the hourly runs. Served, never hard-coded twice. */
    @GetMapping("/coach/limits")
    public ApiResponse<Map<String, Object>> limits() {
        return ApiResponse.ok(coachService.limits(runsPerHour));
    }

    /** The seeker's own applications, for the "For one of my applied jobs" picker. */
    @GetMapping("/coach/targets")
    public ApiResponse<List<Map<String, Object>>> targets(HttpSession session) {
        UserEntity u = authService.requireUser(session);
        AuthContext.requireRole(session, "SEEKER");
        return ApiResponse.ok(coachService.targetApplications(u.id));
    }

    /**
     * The answer the page shows when even the rule result could not be built.
     * Deliberately shaped like a normal result so the page has one code path.
     */
    private static Map<String, Object> errorBody() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("source", CoachResult.SOURCE_RULES);
        out.put("note", "Something went wrong building the tips. Try again in a moment.");
        out.put("summary", "");
        out.put("strengths", List.of());
        out.put("fixes", List.of());
        out.put("bulletRewrites", List.of());
        out.put("missingKeywords", List.of());
        return out;
    }

    /** 400 with the friendly sentence the page shows. */
    @ExceptionHandler(CoachService.BadRequest.class)
    public ResponseEntity<ApiResponse<Object>> handleBadRequest(CoachService.BadRequest e) {
        return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
    }

    /** 404 for an application that is not this seeker's. */
    @ExceptionHandler(CoachService.NotFound.class)
    public ResponseEntity<ApiResponse<Object>> handleNotFound(CoachService.NotFound e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error(e.getMessage()));
    }

    private static String stringOrNull(Object v) {
        return v == null ? null : String.valueOf(v);
    }
}
