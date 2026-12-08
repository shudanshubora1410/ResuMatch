package com.resumatch.applications;

import com.resumatch.ats.CompanyScoreEntity;
import com.resumatch.ats.CompanyScoreRepository;
import com.resumatch.ats.CompanyScoreService;
import com.resumatch.auth.AuthService;
import com.resumatch.common.ApiResponse;
import com.resumatch.common.ApplicationStatus;
import com.resumatch.common.AuthContext;
import com.resumatch.jobs.JobPostingEntity;
import com.resumatch.jobs.JobPostingRepository;
import com.resumatch.jobs.JobSkillRepository;
import com.resumatch.resume.ResumeExtractionEntity;
import com.resumatch.resume.ResumeExtractionRepository;
import com.resumatch.user.CompanyRepository;
import com.resumatch.user.UserEntity;
import jakarta.servlet.http.HttpSession;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
public class ApplicationController {

    private final ApplicationService appService;
    private final ApplicationRepository appRepo;
    private final ApplicationStatusHistoryRepository historyRepo;
    private final CompanyScoreRepository companyScoreRepo;
    private final AuthService authService;
    private final JobPostingRepository jobRepo;
    private final JobSkillRepository jobSkillRepo;
    private final ResumeExtractionRepository extractionRepo;
    private final CompanyRepository companyRepo;
    private final com.resumatch.semantic.SemanticProperties semanticProperties;

    public ApplicationController(ApplicationService appService,
                                 ApplicationRepository appRepo,
                                 ApplicationStatusHistoryRepository historyRepo,
                                 CompanyScoreRepository companyScoreRepo,
                                 AuthService authService,
                                 JobPostingRepository jobRepo,
                                 JobSkillRepository jobSkillRepo,
                                 ResumeExtractionRepository extractionRepo,
                                 CompanyRepository companyRepo,
                                 com.resumatch.semantic.SemanticProperties semanticProperties) {
        this.semanticProperties = semanticProperties;
        this.appService = appService;
        this.appRepo = appRepo;
        this.historyRepo = historyRepo;
        this.companyScoreRepo = companyScoreRepo;
        this.authService = authService;
        this.jobRepo = jobRepo;
        this.jobSkillRepo = jobSkillRepo;
        this.extractionRepo = extractionRepo;
        this.companyRepo = companyRepo;
    }

    @PostMapping("/api/seeker/jobs/{jobId}/apply")
    public ApiResponse<Map<String, Object>> apply(@PathVariable Long jobId,
                                                  @RequestBody Map<String, Object> body,
                                                  HttpSession session) {
        UserEntity u = authService.requireUser(session);
        AuthContext.requireRole(session, "SEEKER");
        Long resumeVersionId = ((Number) body.get("resumeVersionId")).longValue();
        ApplicationEntity app = appService.apply(u, jobId, resumeVersionId);
        CompanyScoreEntity cs = companyScoreRepo.findFirstByApplicationIdOrderByComputedAtDesc(app.id).orElse(null);
        return ApiResponse.ok("Application submitted", Map.of(
                "applicationId", app.id,
                "status", app.status.name(),
                "companyScore", cs == null ? null : cs.totalScore));
    }

    @GetMapping("/api/seeker/applications")
    public ApiResponse<List<Map<String, Object>>> myApplications(HttpSession session) {
        UserEntity u = authService.requireUser(session);
        AuthContext.requireRole(session, "SEEKER");
        var apps = appRepo.findBySeekerIdOrderByAppliedAtDesc(u.id);
        List<Map<String, Object>> out = new ArrayList<>();
        for (var a : apps) {
            var job = jobRepo.findById(a.jobId).orElse(null);
            var cs = companyScoreRepo.findFirstByApplicationIdOrderByComputedAtDesc(a.id).orElse(null);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("applicationId", a.id);
            m.put("jobId", a.jobId);
            m.put("jobTitle", job == null ? null : job.title);
            m.put("status", a.status.name());
            m.put("appliedAt", a.appliedAt);
            m.put("statusUpdatedAt", a.statusUpdatedAt);
            if (cs != null) {
                putScoreFields(m, cs);
                m.put("semanticMatches", semanticMatchesOf(cs));
            } else {
                m.put("totalScore", null);
                m.put("ruleScore", null);
                m.put("semanticScore", null);
                m.put("semanticAvailable", false);
                m.put("semanticMatches", List.of());
            }
            m.put("matchedSkills", cs == null ? null : cs.getMatchedSkills());
            m.put("missingSkills", cs == null ? null : cs.getMissingSkills());
            m.put("recommendations", cs == null ? null : cs.getRecommendations());
            out.add(m);
        }
        return ApiResponse.ok(out);
    }

    @GetMapping("/api/seeker/company-scores")
    public ApiResponse<List<Map<String, Object>>> companyScores(HttpSession session) {
        UserEntity u = authService.requireUser(session);
        AuthContext.requireRole(session, "SEEKER");
        var apps = appRepo.findBySeekerIdOrderByAppliedAtDesc(u.id);
        List<Map<String, Object>> out = new ArrayList<>();
        for (var a : apps) {
            var job = jobRepo.findById(a.jobId).orElse(null);
            var cs = companyScoreRepo.findFirstByApplicationIdOrderByComputedAtDesc(a.id).orElse(null);
            if (cs == null) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("applicationId", a.id);
            m.put("jobId", a.jobId);
            m.put("jobTitle", job == null ? null : job.title);
            putScoreFields(m, cs);
            m.put("semanticMatches", semanticMatchesOf(cs));
            m.put("mustHaveScore", cs.mustHaveScore);
            m.put("niceToHaveScore", cs.niceToHaveScore);
            m.put("experienceScore", cs.experienceScore);
            m.put("educationScore", cs.educationScore);
            m.put("formattingScore", cs.formattingScore);
            m.put("matchedSkills", cs.getMatchedSkills());
            m.put("missingSkills", cs.getMissingSkills());
            m.put("recommendations", cs.getRecommendations());
            m.put("explanation", cs.explanationJson);
            // Phase 2e: display-only facts (label, one-line summary, AI skills with
            // quotes, plain recommendations, staleness). No number here is new.
            m.put("display", displayOf(cs, job));
            out.add(m);
        }
        out.sort((a, b) -> Double.compare((Double) b.get("totalScore"), (Double) a.get("totalScore")));
        return ApiResponse.ok(out);
    }

    /**
     * Recomputes the logged-in seeker's OWN scores, one application at a time.
     *
     * <p>Sequential on purpose: each application can make one embedding batch
     * and one chat call, and firing them in parallel is what drew a wall of 503s
     * in Phase 2d. If the AI half fails for one application the rule-only score
     * for that one is kept and the sweep carries on - a refresh must never leave
     * a seeker with fewer scores than they started with.</p>
     *
     * <p>Scoping is by the session's user id only. There is no seeker id in the
     * request, so one seeker cannot refresh (or even discover) another's
     * applications.</p>
     */
    @PostMapping("/api/seeker/company-scores/refresh")
    public ApiResponse<Map<String, Object>> refreshCompanyScores(
            @RequestParam(required = false) Long applicationId,
            HttpSession session) {
        UserEntity u = authService.requireUser(session);
        AuthContext.requireRole(session, "SEEKER");
        var apps = appRepo.findBySeekerIdOrderByAppliedAtDesc(u.id);
        // Optional single-application mode. The page walks its own list one at a
        // time so it can say "Refreshing 3 of 7…" honestly instead of guessing.
        // Filtering happens AFTER the seeker-scoped query, so an application id
        // belonging to someone else simply matches nothing.
        if (applicationId != null) {
            apps = apps.stream().filter(a -> a.id.equals(applicationId)).toList();
        }
        int total = apps.size();
        int refreshed = 0;
        List<String> failed = new ArrayList<>();
        for (var a : apps) {
            var ex = extractionRepo.findFirstByResumeVersionIdOrderByCreatedAtDesc(a.resumeVersionId)
                    .orElse(null);
            if (ex == null) {
                failed.add("application " + a.id + ": no parsed resume");
                continue;
            }
            try {
                appService.computeAndStoreCompanyScore(a, ex, null);
                refreshed++;
            } catch (RuntimeException e) {
                // Keep the row that is already there; say which one did not update.
                failed.add("application " + a.id + ": " + e.getClass().getSimpleName());
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("refreshed", refreshed);
        out.put("failed", failed);
        out.put("scoringVersion", CompanyScoreService.SCORING_VERSION);
        return ApiResponse.ok("Scores refreshed", out);
    }

    @PostMapping("/api/seeker/simulate-score")
    public ApiResponse<Map<String, Object>> simulate(@RequestBody Map<String, Object> body, HttpSession session) {
        UserEntity u = authService.requireUser(session);
        AuthContext.requireRole(session, "SEEKER");
        Long resumeVersionId = ((Number) body.get("resumeVersionId")).longValue();
        Long jobId = ((Number) body.get("jobId")).longValue();
        @SuppressWarnings("unchecked")
        List<String> hypothetical = (List<String>) body.getOrDefault("hypotheticalSkills", List.of());

        // What-if must never write to the database. It answers "what would my
        // score be if I also had these skills?" - persisting that result would
        // create a second company_scores row for the same application, which
        // crashes the recruiter's applicant list ("Duplicate key") and would
        // overwrite the real score with a hypothetical one.
        var app = appRepo.findByJobIdAndSeekerId(jobId, u.id).orElse(null);
        var job = jobRepo.findById(jobId).orElseThrow();
        var ex = extractionRepo.findFirstByResumeVersionIdOrderByCreatedAtDesc(resumeVersionId).orElseThrow();
        // Baseline and projection are computed in the SAME request, from the same
        // resume: the "now" number the page shows can never disagrees with the
        // "with X" number next to it because a stored score drifted in between.
        // Neither run writes anything.
        Map<String, Object> dto;
        if (app == null) {
            // transient application object - never saved, used only so the
            // scoring code has the jobId / resumeVersionId it needs
            var transientApp = new ApplicationEntity();
            transientApp.seekerId = u.id;
            transientApp.jobId = jobId;
            transientApp.resumeVersionId = resumeVersionId;
            transientApp.status = ApplicationStatus.APPLIED;
            var baseline = appService.computeCompanyScore(transientApp, ex, List.of());
            var out = appService.computeCompanyScore(transientApp, ex, hypothetical);
            dto = toSimDto(out, job.title);
            dto.put("baselineTotal", baseline.total);
        } else {
            var baseline = appService.computeCompanyScore(app, ex, List.of());
            var out = appService.computeCompanyScore(app, ex, hypothetical);
            dto = toSimDto(out, job.title);
            dto.put("baselineTotal", baseline.total);
        }
        return ApiResponse.ok(dto);
    }

    /**
     * Shared serialisation of the Phase 2 fields so every endpoint that returns
     * a company score exposes the same shape. Null-safe for pre-Phase 2 rows.
     */
    private static void putScoreFields(Map<String, Object> m, CompanyScoreEntity cs) {
        m.put("totalScore", cs.totalScore);
        m.put("ruleScore", cs.ruleScore == null ? cs.totalScore : cs.ruleScore);
        m.put("semanticScore", cs.semanticScore);
        m.put("semanticAvailable", cs.semanticAvailable != null && cs.semanticAvailable);
    }

    /** Reads the "matches" array out of explanation_json.semantic (display only). */
    @SuppressWarnings("unchecked")
    private static List<?> matchesOf(Object semantic) {
        if (semantic instanceof com.resumatch.semantic.SemanticResult sr) {
            return sr.available && sr.matches != null ? sr.matches : List.of();
        }
        return List.of();
    }

    private static List<Map<String, Object>> semanticMatchesOf(CompanyScoreEntity cs) {
        if (cs == null || cs.explanationJson == null || cs.explanationJson.isBlank()) {
            return List.of();
        }
        try {
            Map<String, Object> exp = new com.fasterxml.jackson.databind.ObjectMapper().readValue(
                    cs.explanationJson,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
            Object sem = exp.get("semantic");
            if (!(sem instanceof Map)) {
                return List.of();
            }
            Object matches = ((Map<String, Object>) sem).get("matches");
            return matches instanceof List ? (List<Map<String, Object>>) matches : List.of();
        } catch (Exception e) {
            return List.of();
        }
    }

    /**
     * The display block for one stored score. Every field is derived from the
     * row that already exists; nothing is recomputed here.
     */
    private Map<String, Object> displayOf(CompanyScoreEntity cs, JobPostingEntity job) {
        String companyName = null;
        if (job != null && job.companyId != null) {
            companyName = companyRepo.findById(job.companyId).map(c -> c.companyName).orElse(null);
        }
        List<com.resumatch.jobs.JobSkillEntity> skills =
                job == null ? List.of() : jobSkillRepo.findByJobId(job.id);
        Map<String, Object> display = ScoreDisplay.view(cs, job, skills, companyName,
                CompanyScoreService.SCORING_VERSION, semanticProperties.getHybridWeight());
        display.put("companyName", companyName);
        return display;
    }

    private Map<String, Object> toSimDto(com.resumatch.ats.CompanyScoreService.ScoreOutput out, String jobTitle) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jobTitle", jobTitle);
        m.put("total", out.total);
        m.put("ruleScore", out.ruleScore);
        m.put("baseScore", out.baseScore);
        m.put("semanticScore", out.semanticScore);
        m.put("semanticAvailable", out.semanticAvailable);
        // Same shape as the other endpoints: semanticMatches is always a LIST of
        // {skill, importance, cosine, snippet}; the full detail (weights, raw
        // cosine, coverage) stays under "semantic" for the what-if panel.
        m.put("semanticMatches", matchesOf(out.semantic));
        m.put("semantic", out.semantic);
        m.put("mustHave", out.mustHave);
        m.put("niceToHave", out.niceToHave);
        m.put("experience", out.experience);
        m.put("education", out.education);
        m.put("formatting", out.formatting);
        m.put("matchedMust", out.matchedSkills);
        m.put("matchedNice", out.matchedNice);
        m.put("missingMust", out.missingSkills);
        m.put("missingNice", out.missingNice);
        m.put("recommendations", out.recommendations);
        return m;
    }

    @PatchMapping("/api/recruiter/applications/{applicationId}/status")
    public ApiResponse<Map<String, Object>> updateStatus(@PathVariable Long applicationId,
                                                          @RequestBody Map<String, Object> body,
                                                          HttpSession session) {
        UserEntity u = authService.requireUser(session);
        AuthContext.requireRole(session, "RECRUITER");
        ApplicationStatus s = ApplicationStatus.valueOf((String) body.get("status"));
        String notes = (String) body.get("notes");
        ApplicationEntity a = appService.updateStatus(u, applicationId, s, notes);
        return ApiResponse.ok("Status updated", Map.of(
                "applicationId", a.id, "status", a.status.name(),
                "statusUpdatedAt", a.statusUpdatedAt));
    }

    @GetMapping("/api/recruiter/applications/{applicationId}/history")
    public ApiResponse<List<ApplicationStatusHistoryEntity>> history(@PathVariable Long applicationId, HttpSession session) {
        UserEntity u = authService.requireUser(session);
        AuthContext.requireRole(session, "RECRUITER");
        var app = appRepo.findById(applicationId).orElseThrow(() -> new java.util.NoSuchElementException("Application not found"));
        var job = jobRepo.findById(app.jobId).orElseThrow();
        if (!job.recruiterId.equals(u.id)) throw new SecurityException("Not your job");
        return ApiResponse.ok(historyRepo.findByApplicationIdOrderByChangedAtAsc(applicationId));
    }

    @PostMapping("/api/recruiter/jobs/{jobId}/bulk-status")
    public ApiResponse<Map<String, Object>> bulkStatus(@PathVariable Long jobId,
                                                        @RequestBody Map<String, Object> body,
                                                        HttpSession session) {
        UserEntity u = authService.requireUser(session);
        AuthContext.requireRole(session, "RECRUITER");
        double min = body.get("minScore") == null ? 0 : ((Number) body.get("minScore")).doubleValue();
        double max = body.get("maxScore") == null ? 100 : ((Number) body.get("maxScore")).doubleValue();
        ApplicationStatus s = ApplicationStatus.valueOf((String) body.get("status"));
        return ApiResponse.ok("Bulk update complete", appService.bulkUpdateByScore(u, jobId, min, max, s));
    }
}
