package com.resumatch.admin;

import com.resumatch.auth.AuthService;
import com.resumatch.common.ApiResponse;
import com.resumatch.common.AuthContext;
import com.resumatch.semantic.SemanticCalibrationService;
import com.resumatch.semantic.SemanticProperties;
import jakarta.servlet.http.HttpSession;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Calibration aid for the semantic layer. Off unless someone explicitly asks
 * for it, because it is an expensive, read-only diagnostics endpoint:
 *
 * <pre>
 *   SEMANTIC_CALIBRATION=true   (resumatch.semantic.calibration-endpoint)
 *   GET /api/admin/semantic/calibration   [ADMIN]
 * </pre>
 *
 * <p>It reuses the embedding cache, so running it twice on the same data costs
 * nothing the second time.</p>
 */
@RestController
@RequestMapping("/api/admin/semantic")
public class AdminSemanticController {

    private final AuthService authService;
    private final SemanticProperties props;
    private final SemanticCalibrationService calibrationService;

    public AdminSemanticController(AuthService authService,
                                   SemanticProperties props,
                                   SemanticCalibrationService calibrationService) {
        this.authService = authService;
        this.props = props;
        this.calibrationService = calibrationService;
    }

    @GetMapping("/calibration")
    public ApiResponse<Map<String, Object>> calibration(HttpSession session) {
        if (!props.isCalibrationEndpoint()) {
            // 404 rather than 403: when the flag is off the endpoint does not exist
            // for anyone, so it should not advertise itself to non-admins either.
            throw new java.util.NoSuchElementException("Not found");
        }
        authService.requireUser(session);
        // Admin-only. AuthContext.requireRole treats ADMIN as a superset, so this
        // is the strict check: exactly ADMIN.
        if (!"ADMIN".equals(AuthContext.role(session))) {
            throw new SecurityException("Forbidden: requires role ADMIN");
        }
        return ApiResponse.ok(calibrationService.report());
    }
}
