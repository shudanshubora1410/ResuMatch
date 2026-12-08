package com.resumatch.jd;

import com.resumatch.auth.AuthService;
import com.resumatch.common.ApiResponse;
import com.resumatch.common.AuthContext;
import com.resumatch.user.UserEntity;
import jakarta.servlet.http.HttpSession;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Two endpoints: check a pasted job description, and list what you checked
 * recently. Both are seeker-only and both answer with the same envelope the rest
 * of the API uses.
 */
@RestController
@RequestMapping("/api/seeker")
public class JdCheckController {

    private final JdCheckService checkService;
    private final JdRateLimiter rateLimiter;
    private final AuthService authService;

    public JdCheckController(JdCheckService checkService,
                             JdRateLimiter rateLimiter,
                             AuthService authService) {
        this.checkService = checkService;
        this.rateLimiter = rateLimiter;
        this.authService = authService;
    }

    @PostMapping("/jd-check")
    public ResponseEntity<ApiResponse<Map<String, Object>>> check(@RequestBody(required = false) Map<String, Object> body,
                                                                 HttpSession session) {
        // 401 before 403: not being logged in is a different problem from being
        // logged in as the wrong kind of user, and the page shows both.
        UserEntity u = authService.requireUser(session);
        AuthContext.requireRole(session, "SEEKER");

        Map<String, Object> safe = body == null ? Map.of() : body;
        String jdText = stringOrNull(safe.get("jdText"));
        String title = stringOrNull(safe.get("title"));
        String company = stringOrNull(safe.get("company"));

        // A list being present (even empty) is what turns parsing off. An empty
        // required list after removing every chip means "score me against nothing
        // required", which is a real thing to ask.
        List<String> required = stringList(safe.get("requiredSkills"));
        List<String> bonus = stringList(safe.get("bonusSkills"));
        boolean overridden = safe.containsKey("requiredSkills") || safe.containsKey("bonusSkills");

        if (!overridden && !rateLimiter.tryAcquire(u.id)) {
            long wait = rateLimiter.secondsUntilFree(u.id);
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(ApiResponse.error("You can check " + rateLimiter.maxPerWindow()
                            + " jobs per hour. Try again later."));
        }

        JdCheckService.CheckResult result = checkService.check(u.id, jdText, title, company,
                overridden ? required : null, overridden ? bonus : null);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("display", result.display());
        out.put("extracted", result.extracted());
        out.put("score", result.score());
        // What it was scored against: file name and upload date, both read from
        // rows that already existed.
        out.put("resume", result.resume());
        // Flat as well, so the page can hand the record straight to the shared
        // renderer without unpacking it first.
        out.putAll(result.score());
        return ResponseEntity.ok(ApiResponse.ok("Score ready", out));
    }

    /**
     * The limits the form should use. Served rather than hard-coded in the page
     * so the character counter can never disagree with what the server accepts.
     */
    @GetMapping("/jd-check/limits")
    public ApiResponse<Map<String, Object>> limits() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("maxChars", checkService.maxJdChars());
        out.put("minChars", JdCheckService.MIN_JD_CHARS);
        out.put("rateLimitPerHour", rateLimiter.maxPerWindow());
        return ApiResponse.ok(out);
    }

    @GetMapping("/jd-check/history")
    public ApiResponse<List<Map<String, Object>>> history(HttpSession session) {
        UserEntity u = authService.requireUser(session);
        AuthContext.requireRole(session, "SEEKER");
        return ApiResponse.ok(checkService.history(u.id));
    }

    /** 400 with the friendly sentence the page shows, not a stack trace. */
    @ExceptionHandler(JdCheckService.BadRequest.class)
    public ResponseEntity<ApiResponse<Object>> handleBadRequest(JdCheckService.BadRequest e) {
        return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
    }

    private static String stringOrNull(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    @SuppressWarnings("unchecked")
    private static List<String> stringList(Object v) {
        if (!(v instanceof List<?> list)) {
            return new ArrayList<>();
        }
        List<String> out = new ArrayList<>();
        for (Object o : list) {
            if (o != null) {
                out.add(String.valueOf(o));
            }
        }
        return out;
    }
}
