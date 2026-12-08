package com.resumatch.ai;

import com.resumatch.auth.AuthService;
import com.resumatch.common.ApiResponse;
import com.resumatch.common.AuthContext;
import com.resumatch.user.UserEntity;
import jakarta.servlet.http.HttpSession;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/ai")
public class AiController {

    private final GeminiService gemini;
    private final AiService ai;
    private final AuthService authService;

    public AiController(GeminiService gemini, AiService ai, AuthService authService) {
        this.gemini = gemini;
        this.ai = ai;
        this.authService = authService;
    }

    /** Existing contract: {description, aiConfigured}. Unchanged shape. */
    @PostMapping("/suggest-description")
    public ApiResponse<Map<String, Object>> suggestDescription(@RequestBody Map<String, Object> body,
                                                               HttpSession session) {
        UserEntity u = authService.requireUser(session);
        AuthContext.requireRole(session, "RECRUITER");
        String title = (String) body.getOrDefault("title", "");
        @SuppressWarnings("unchecked")
        List<String> skills = (List<String>) body.getOrDefault("skills", List.of());
        String type = (String) body.getOrDefault("employmentType", "Full-time");
        String description = gemini.suggestJobDescription(title, skills, type);
        return ApiResponse.ok("ok", Map.of(
                "description", description,
                "aiConfigured", gemini.isConfigured()));
    }

    /**
     * Provider status for the current deployment. Any logged-in user.
     * Never returns key material - only provider names and booleans.
     */
    @GetMapping("/status")
    public ApiResponse<Map<String, Object>> status(HttpSession session) {
        authService.requireUser(session);
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("chatProvider", ai.chatProviderName());
        status.put("chatConfigured", ai.isChatConfigured());
        status.put("embeddingProvider", ai.embeddingProviderName());
        status.put("embeddingConfigured", ai.isEmbeddingConfigured());
        status.put("fallbackEnabled", ai.isFallbackEnabled());
        status.put("interactiveBudgetSeconds", ai.interactiveBudgetSeconds());
        // Which providers we are currently leaving alone, and until when. A
        // paused provider is skipped instantly, so this is the honest answer to
        // "why did my score skip the AI?".
        java.util.Map<String, Object> paused = ai.cooldownSnapshot();
        status.put("pausedProviders", paused);
        boolean anyPaused = !paused.isEmpty();
        status.put("paused", anyPaused);
        status.put("pausedUntil", anyPaused ? paused.values().iterator().next()
                .toString() : null);
        return ApiResponse.ok("ok", status);
    }
}
