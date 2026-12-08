package com.resumatch.applications;

import com.resumatch.ats.CompanyScoreEntity;
import com.resumatch.ats.CompanyScoreRepository;
import com.resumatch.ats.CompanyScoreService;
import com.resumatch.auth.AuthService;
import com.resumatch.common.ApiResponse;
import com.resumatch.jobs.JobPostingRepository;
import com.resumatch.jobs.JobSkillRepository;
import com.resumatch.resume.ResumeExtractionEntity;
import com.resumatch.resume.ResumeExtractionRepository;
import com.resumatch.user.CompanyRepository;
import com.resumatch.user.UserEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpSession;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * The refresh endpoint, which is the only new write path in Phase 2e.
 *
 * <p>No Spring context: the controller is constructed directly with mocks, the
 * same style as {@code AdminSemanticControllerTest}. That is enough to pin the
 * three things that matter - a seeker can only refresh their OWN scores, one
 * failing application does not stop or lose the others, and the role check is
 * enforced.</p>
 */
class ScoreRefreshTest {

    /** Stands in for the scoring chain; records the order it was called in. */
    static class RecordingApplicationService extends ApplicationService {
        final List<Long> refreshed = new ArrayList<>();
        final List<Long> failFor = new ArrayList<>();

        RecordingApplicationService() {
            // Eighteen collaborators; this test only exercises refresh().
            super(null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, null, null);
        }

        @Override
        public CompanyScoreService.ScoreOutput computeAndStoreCompanyScore(ApplicationEntity app,
                                                                          ResumeExtractionEntity ex,
                                                                          List<String> hypotheticalSkills) {
            if (failFor.contains(app.id)) {
                // What a failing AI / storage chain looks like from here.
                throw new IllegalStateException("simulated failure");
            }
            refreshed.add(app.id);
            return new CompanyScoreService.ScoreOutput();
        }
    }

    private ApplicationRepository appRepo;
    private ResumeExtractionRepository extractionRepo;
    private AuthService authService;
    private RecordingApplicationService appService;
    private ApplicationController controller;
    private UserEntity priya;

    @BeforeEach
    void setUp() {
        appRepo = mock(ApplicationRepository.class);
        extractionRepo = mock(ResumeExtractionRepository.class);
        authService = mock(AuthService.class);
        appService = new RecordingApplicationService();
        priya = new UserEntity();
        priya.id = 42L;
        priya.role = com.resumatch.common.Role.SEEKER;
        when(authService.requireUser(any())).thenReturn(priya);

        controller = new ApplicationController(appService, appRepo, null,
                mock(CompanyScoreRepository.class), authService,
                mock(JobPostingRepository.class), mock(JobSkillRepository.class),
                extractionRepo, mock(CompanyRepository.class),
                new com.resumatch.semantic.SemanticProperties());
    }

    private static MockHttpSession seekerSession() {
        MockHttpSession s = new MockHttpSession();
        s.setAttribute("userId", 42L);
        s.setAttribute("role", "SEEKER");
        return s;
    }

    private static ApplicationEntity app(long id, long seekerId, long versionId) {
        ApplicationEntity a = new ApplicationEntity();
        a.id = id;
        a.seekerId = seekerId;
        a.resumeVersionId = versionId;
        a.jobId = 7L;
        return a;
    }

    private static ResumeExtractionEntity extraction() {
        ResumeExtractionEntity ex = new ResumeExtractionEntity();
        ex.extractedText = "resume text";
        return ex;
    }

    // ------------------------------------------------------------- ownership

    @Test
    void refreshOnlyTouchesTheLoggedInSeekersApplications() {
        when(appRepo.findBySeekerIdOrderByAppliedAtDesc(42L)).thenReturn(List.of(
                app(1, 42, 100), app(2, 42, 100)));
        when(extractionRepo.findFirstByResumeVersionIdOrderByCreatedAtDesc(anyLong()))
                .thenReturn(Optional.of(extraction()));

        ApiResponse<Map<String, Object>> out = controller.refreshCompanyScores(null, seekerSession());

        assertTrue(out.success);
        assertEquals(List.of(1L, 2L), appService.refreshed);
        verify(appRepo, times(1)).findBySeekerIdOrderByAppliedAtDesc(42L);
        verify(appRepo, never()).findBySeekerIdOrderByAppliedAtDesc(argThat(id -> id != 42L));
    }

    @Test
    void singleApplicationModeOnlyRefreshesThatOneOfMine() {
        // The page walks its list one application at a time so it can report
        // "Refreshing 2 of 5". The id must be filtered inside the seeker's own
        // list, never looked up globally.
        when(appRepo.findBySeekerIdOrderByAppliedAtDesc(42L)).thenReturn(List.of(
                app(1, 42, 100), app(2, 42, 100), app(3, 42, 100)));
        when(extractionRepo.findFirstByResumeVersionIdOrderByCreatedAtDesc(anyLong()))
                .thenReturn(Optional.of(extraction()));

        ApiResponse<Map<String, Object>> out =
                controller.refreshCompanyScores(2L, seekerSession());

        assertEquals(List.of(2L), appService.refreshed);
        assertEquals(1, out.data.get("total"));
        assertEquals(1, out.data.get("refreshed"));
    }

    @Test
    void singleApplicationModeCannotPickUpAnotherSeekersApplication() {
        // Application 9 belongs to seeker 77. Priya's list does not contain it,
        // so the filter matches nothing and nothing is recomputed.
        when(appRepo.findBySeekerIdOrderByAppliedAtDesc(42L)).thenReturn(List.of(
                app(1, 42, 100)));
        when(extractionRepo.findFirstByResumeVersionIdOrderByCreatedAtDesc(anyLong()))
                .thenReturn(Optional.of(extraction()));

        ApiResponse<Map<String, Object>> out =
                controller.refreshCompanyScores(9L, seekerSession());

        assertTrue(appService.refreshed.isEmpty());
        assertEquals(0, out.data.get("total"));
    }

    @Test
    void aSeekerCannotRefreshSomeoneElsesScores() {
        // The request carries no user id at all; it comes from the session. A
        // session claiming another user is simply a different session user.
        MockHttpSession other = new MockHttpSession();
        other.setAttribute("userId", 99L);
        other.setAttribute("role", "SEEKER");
        UserEntity someone = new UserEntity();
        someone.id = 99L;
        someone.role = com.resumatch.common.Role.SEEKER;
        when(authService.requireUser(any())).thenReturn(someone);
        when(appRepo.findBySeekerIdOrderByAppliedAtDesc(99L)).thenReturn(List.of());

        controller.refreshCompanyScores(null, other);

        verify(appRepo).findBySeekerIdOrderByAppliedAtDesc(99L);
        verify(appRepo, never()).findBySeekerIdOrderByAppliedAtDesc(42L);
    }

    @Test
    void aRecruiterIsForbidden() {
        MockHttpSession recruiter = new MockHttpSession();
        recruiter.setAttribute("userId", 5L);
        recruiter.setAttribute("role", "RECRUITER");

        assertThrows(SecurityException.class, () -> controller.refreshCompanyScores(null, recruiter));
        assertTrue(appService.refreshed.isEmpty(), "no work may happen for the wrong role");
    }

    @Test
    void anUnauthenticatedRequestIsRejectedBeforeAnyWork() {
        when(authService.requireUser(any())).thenThrow(new SecurityException("Not authenticated"));
        MockHttpSession empty = new MockHttpSession();

        assertThrows(SecurityException.class, () -> controller.refreshCompanyScores(null, empty));
        verifyNoInteractions(appRepo, extractionRepo);
    }

    // ------------------------------------------------------ failure handling

    @Test
    void oneFailingApplicationDoesNotStopOrLoseTheOthers() {
        when(appRepo.findBySeekerIdOrderByAppliedAtDesc(42L)).thenReturn(List.of(
                app(1, 42, 100), app(2, 42, 100), app(3, 42, 100)));
        when(extractionRepo.findFirstByResumeVersionIdOrderByCreatedAtDesc(anyLong()))
                .thenReturn(Optional.of(extraction()));
        appService.failFor.add(2L);

        ApiResponse<Map<String, Object>> out = controller.refreshCompanyScores(null, seekerSession());

        assertEquals(List.of(1L, 3L), appService.refreshed, "the sweep carries on past a failure");
        assertEquals(3, out.data.get("total"));
        assertEquals(2, out.data.get("refreshed"));
        List<?> failed = (List<?>) out.data.get("failed");
        assertEquals(1, failed.size());
        assertTrue(String.valueOf(failed.get(0)).contains("application 2"), String.valueOf(failed.get(0)));
    }

    @Test
    void anApplicationWithoutAParsedResumeIsSkippedNotFatal() {
        when(appRepo.findBySeekerIdOrderByAppliedAtDesc(42L)).thenReturn(List.of(
                app(1, 42, 100), app(2, 42, 200)));
        when(extractionRepo.findFirstByResumeVersionIdOrderByCreatedAtDesc(eq(100L)))
                .thenReturn(Optional.of(extraction()));
        when(extractionRepo.findFirstByResumeVersionIdOrderByCreatedAtDesc(eq(200L)))
                .thenReturn(Optional.empty());

        ApiResponse<Map<String, Object>> out = controller.refreshCompanyScores(null, seekerSession());

        assertEquals(List.of(1L), appService.refreshed);
        assertEquals(1, ((List<?>) out.data.get("failed")).size());
    }

    @Test
    void theResultReportsTheCurrentScoringVersion() {
        when(appRepo.findBySeekerIdOrderByAppliedAtDesc(42L)).thenReturn(List.of(app(1, 42, 100)));
        when(extractionRepo.findFirstByResumeVersionIdOrderByCreatedAtDesc(anyLong()))
                .thenReturn(Optional.of(extraction()));

        ApiResponse<Map<String, Object>> out = controller.refreshCompanyScores(null, seekerSession());

        assertEquals(CompanyScoreService.SCORING_VERSION, out.data.get("scoringVersion"));
    }

    // ------------------------------------------------------- version on rows

    @Test
    void aStoredRowCarriesTheVersionAndTheRuleScoreSeparately() {
        CompanyScoreEntity cs = new CompanyScoreEntity();
        cs.scoringVersion = CompanyScoreService.SCORING_VERSION;
        cs.baseScore = 27.0;
        cs.ruleScore = 27.0;
        cs.totalScore = 36.3;
        cs.mustHaveScore = 0.0;
        cs.niceToHaveScore = 6.0;

        assertEquals(2, cs.scoringVersion, "Phase 2e bumps the version so old rows read as older");
        assertFalse(ScoreDisplay.isStale(cs, CompanyScoreService.SCORING_VERSION));
        assertNotNull(cs.baseScore);
    }
}
