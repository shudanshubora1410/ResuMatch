package com.resumatch.admin;

import com.resumatch.auth.AuthService;
import com.resumatch.common.ApiResponse;
import com.resumatch.semantic.SemanticCalibrationService;
import com.resumatch.semantic.SemanticProperties;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.*;

/**
 * No Spring context: the controller is constructed directly, which is enough to
 * pin down the two things that matter — the flag gates it, and the role check is
 * strict ADMIN.
 */
class AdminSemanticControllerTest {

    /** Records whether the report was ever built (it must not be when gated). */
    private static class CountingCalibrationService extends SemanticCalibrationService {
        int calls;

        CountingCalibrationService() {
            // Ten collaborators; this test only cares about the gate and the role check.
            super(null, null, null, null, null, null, null, null,
                    new SemanticProperties(), null, null);
        }

        @Override
        public Map<String, Object> report() {
            calls++;
            return Map.of("stub", true);
        }
    }

    private static HttpSession session(String role) {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("userId", 1L);
        if (role != null) {
            s.setAttribute("role", role);
        }
        return s;
    }

    private static AdminSemanticController controller(boolean enabled, CountingCalibrationService svc) {
        return controller(enabled, svc, true);
    }

    /** @param authenticated whether requireUser() should accept the session */
    private static AdminSemanticController controller(boolean enabled, CountingCalibrationService svc,
                                                     boolean authenticated) {
        SemanticProperties props = new SemanticProperties();
        props.setCalibrationEndpoint(enabled);
        AuthService auth = mock(AuthService.class);
        if (authenticated) {
            when(auth.requireUser(any())).thenReturn(new com.resumatch.user.UserEntity());
        } else {
            when(auth.requireUser(any())).thenThrow(new SecurityException("Not authenticated"));
        }
        return new AdminSemanticController(auth, props, svc);
    }

    @Test
    void disabledByDefault_returns404EvenForAdmin() {
        CountingCalibrationService svc = new CountingCalibrationService();
        AdminSemanticController c = controller(false, svc);

        assertThrows(NoSuchElementException.class, () -> c.calibration(session("ADMIN")));
        assertEquals(0, svc.calls, "a disabled endpoint must not do any work");
    }

    @Test
    void disabledByDefault_whenFlagPropertyIsFalse() {
        assertFalse(new SemanticProperties().isCalibrationEndpoint(),
                "resumatch.semantic.calibration-endpoint must default to false");
    }

    @Test
    void seekerIsForbidden() {
        CountingCalibrationService svc = new CountingCalibrationService();
        AdminSemanticController c = controller(true, svc);

        SecurityException ex = assertThrows(SecurityException.class, () -> c.calibration(session("SEEKER")));
        assertTrue(ex.getMessage().contains("ADMIN"), ex.getMessage());
        assertEquals(0, svc.calls);
    }

    @Test
    void recruiterIsForbidden() {
        CountingCalibrationService svc = new CountingCalibrationService();
        AdminSemanticController c = controller(true, svc);

        assertThrows(SecurityException.class, () -> c.calibration(session("RECRUITER")));
        assertEquals(0, svc.calls);
    }

    @Test
    void anonymousIsRejected() {
        CountingCalibrationService svc = new CountingCalibrationService();
        AdminSemanticController c = controller(true, svc, false);

        assertThrows(SecurityException.class, () -> c.calibration(new MockHttpSession()));
        assertEquals(0, svc.calls);
    }

    @Test
    void adminGetsTheReport() {
        CountingCalibrationService svc = new CountingCalibrationService();
        AdminSemanticController c = controller(true, svc);

        ApiResponse<Map<String, Object>> out = c.calibration(session("ADMIN"));

        assertTrue(out.success, out.message);
        assertEquals(Boolean.TRUE, out.data.get("stub"));
        assertEquals(1, svc.calls);
    }
}
