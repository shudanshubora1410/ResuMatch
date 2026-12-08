package com.resumatch.applications;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.resumatch.ats.*;
import com.resumatch.common.ApplicationStatus;
import com.resumatch.common.JobStatus;
import com.resumatch.jobs.JobPostingEntity;
import com.resumatch.jobs.JobPostingRepository;
import com.resumatch.jobs.JobSkillEntity;
import com.resumatch.jobs.JobSkillRepository;
import com.resumatch.notifications.EmailService;
import com.resumatch.resume.ResumeExtractionEntity;
import com.resumatch.resume.ResumeExtractionRepository;
import com.resumatch.resume.ResumeFormatFlagEntity;
import com.resumatch.resume.ResumeFormatFlagRepository;
import com.resumatch.semantic.HybridScoreService;
import com.resumatch.semantic.SemanticMatchService;
import com.resumatch.semantic.SemanticProperties;
import com.resumatch.semantic.SemanticResult;
import com.resumatch.semantic.SkillQuery;
import com.resumatch.ai.AiService;
import com.resumatch.skills.AliasIndexService;
import com.resumatch.user.CompanyRepository;
import com.resumatch.user.NotificationRepository;
import com.resumatch.user.UserEntity;
import com.resumatch.user.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

@Service
public class ApplicationService {
    private final ApplicationRepository appRepo;
    private final ApplicationStatusHistoryRepository historyRepo;
    private final JobPostingRepository jobRepo;
    private final JobSkillRepository jobSkillRepo;
    private final ResumeExtractionRepository extractionRepo;
    private final ResumeFormatFlagRepository flagRepo;
    private final CompanyScoreRepository companyScoreRepo;
    private final GeneralScoreRepository generalScoreRepo;
    private final AliasIndexService aliasIndexService;
    private final CompanyScoreService companyScoreService;
    private final UserRepository userRepo;
    private final EmailService email;
    private final NotificationRepository notificationRepo;
    private final SemanticMatchService semanticMatchService;
    private final HybridScoreService hybridScoreService;
    private final SemanticProperties semanticProperties;
    private final AiService aiService;
    private final CompanyRepository companyRepo;
    private final ObjectMapper json = new ObjectMapper();

    public ApplicationService(ApplicationRepository appRepo,
                              ApplicationStatusHistoryRepository historyRepo,
                              JobPostingRepository jobRepo,
                              JobSkillRepository jobSkillRepo,
                              ResumeExtractionRepository extractionRepo,
                              ResumeFormatFlagRepository flagRepo,
                              CompanyScoreRepository companyScoreRepo,
                              GeneralScoreRepository generalScoreRepo,
                              AliasIndexService aliasIndexService,
                              CompanyScoreService companyScoreService,
                              UserRepository userRepo,
                              EmailService email,
                              NotificationRepository notificationRepo,
                              SemanticMatchService semanticMatchService,
                              HybridScoreService hybridScoreService,
                              SemanticProperties semanticProperties,
                              AiService aiService,
                              CompanyRepository companyRepo) {
        this.appRepo = appRepo;
        this.historyRepo = historyRepo;
        this.jobRepo = jobRepo;
        this.jobSkillRepo = jobSkillRepo;
        this.extractionRepo = extractionRepo;
        this.flagRepo = flagRepo;
        this.companyScoreRepo = companyScoreRepo;
        this.generalScoreRepo = generalScoreRepo;
        this.aliasIndexService = aliasIndexService;
        this.companyScoreService = companyScoreService;
        this.userRepo = userRepo;
        this.email = email;
        this.notificationRepo = notificationRepo;
        this.semanticMatchService = semanticMatchService;
        this.hybridScoreService = hybridScoreService;
        this.semanticProperties = semanticProperties;
        this.aiService = aiService;
        this.companyRepo = companyRepo;
    }

    @Transactional
    public ApplicationEntity apply(UserEntity seeker, Long jobId, Long resumeVersionId) {
        JobPostingEntity job = jobRepo.findById(jobId).orElseThrow(() -> new java.util.NoSuchElementException("Job not found"));
        if (job.status != JobStatus.OPEN) throw new IllegalArgumentException("This job is not open for applications");
        if (appRepo.findByJobIdAndSeekerId(jobId, seeker.id).isPresent())
            throw new IllegalArgumentException("You have already applied to this job");

        ResumeExtractionEntity ex = extractionRepo.findFirstByResumeVersionIdOrderByCreatedAtDesc(resumeVersionId)
                .orElseThrow(() -> new IllegalArgumentException("Resume not parsed yet"));

        ApplicationEntity app = new ApplicationEntity();
        app.jobId = jobId;
        app.seekerId = seeker.id;
        app.resumeVersionId = resumeVersionId;
        app.status = ApplicationStatus.APPLIED;
        app = appRepo.save(app);

        ApplicationStatusHistoryEntity h = new ApplicationStatusHistoryEntity();
        h.applicationId = app.id;
        h.oldStatus = null;
        h.newStatus = ApplicationStatus.APPLIED.name();
        h.changedByUserId = seeker.id;
        h.notes = "Initial application";
        historyRepo.save(h);

        computeAndStoreCompanyScore(app, ex, null);

        // notify recruiter
        UserEntity recruiter = userRepo.findById(job.recruiterId).orElse(null);
        if (recruiter != null) {
            email.send(recruiter.id, "New applicant for " + job.title,
                    seeker.displayName + " just applied to " + job.title + ".");
        }
        return app;
    }

    /**
     * Computes a company score WITHOUT persisting anything.
     *
     * <p>Used by the What-if simulator. The simulator answers "what would my
     * score be if I also had these skills?" - it must not write a score row,
     * because a second row for the same application makes the recruiter's
     * applicant list blow up with "Duplicate key" (Collectors.toMap over
     * company_scores grouped by application_id) and it would overwrite the
     * real score for the application with a hypothetical one.
     */
    public CompanyScoreService.ScoreOutput computeCompanyScore(ApplicationEntity app,
                                                                ResumeExtractionEntity ex,
                                                                List<String> hypotheticalSkills) {
        JobPostingEntity job = jobRepo.findById(app.jobId).orElseThrow();
        List<JobSkillEntity> jobSkills = jobSkillRepo.findByJobId(job.id);
        List<ResumeFormatFlagEntity> flags = flagRepo.findByResumeVersionId(app.resumeVersionId);
        AliasIndex.SkillScan scan = aliasIndexService.get().scan(ex.extractedText == null ? "" : ex.extractedText);
        AliasIndex.SkillScan hyp = aliasIndexService.get().scanHypothetical(hypotheticalSkills);
        GeneralScoreEntity gs = generalScoreRepo.findFirstByResumeVersionIdOrderByScoredAtDesc(app.resumeVersionId).orElse(null);

        // 1. Rule score - untouched, and it is what we fall back to.
        CompanyScoreService.ScoreOutput out = companyScoreService.compute(ex, jobSkills, flags, scan, hyp,
                gs == null ? null : gs.totalScore);
        double ruleScore = out.total;

        // 2. Semantic layer. Never throws; unavailable on any embedding problem.
        SemanticResult semantic = computeSemantic(ex, job, jobSkills, out, hypotheticalSkills);

        // 3. Hybrid blend; identical to ruleScore when semantic is unavailable.
        HybridScoreService.HybridScore hybrid = hybridScoreService.blend(ruleScore, semantic);

        out.ruleScore = hybrid.ruleScore;
        out.baseScore = hybrid.ruleScore;
        out.semanticScore = hybrid.semanticScore;
        out.semanticAvailable = hybrid.semanticAvailable;
        out.total = hybrid.finalScore;
        out.semantic = semantic;
        out.explanationJson = withSemanticExplanation(out, semantic, hybrid);
        // recommendationsJson must be written AFTER the semantic lines are added,
        // otherwise the persisted list would miss them.
        out.recommendations = withSemanticRecommendations(out, semantic, hybrid);
        out.recommendationsJson = writeJson(out.recommendations);
        return out;
    }

    /**
     * Scores a resume against skills that came from a pasted job description.
     *
     * <p>This is the same path the What-if simulator uses, with two differences:
     * the job does not exist (so nothing can be looked up), and the skill list is
     * built from the JD parser rather than from a posting. The transient job
     * object below is never saved - there is no INSERT anywhere in this method,
     * and the caller must not add one. That is the whole point of "check a job":
     * a seeker can measure themselves against an advert they never applied to
     * without creating an application, a score row or a recruiter notification.</p>
     *
     * <p>The resume, its formatting flags and its general score are the real
     * ones, so formatting and experience contribute exactly as they would on a
     * real application.</p>
     */
    public CompanyScoreService.ScoreOutput computeScoreForPastedJob(ResumeExtractionEntity ex,
                                                                    Long resumeVersionId,
                                                                    String jobTitle,
                                                                    String jobDescription,
                                                                    List<JobSkillEntity> jobSkills,
                                                                    List<String> hypotheticalSkills) {
        List<ResumeFormatFlagEntity> flags = flagRepo.findByResumeVersionId(resumeVersionId);
        AliasIndex.SkillScan scan = aliasIndexService.get()
                .scan(ex.extractedText == null ? "" : ex.extractedText);
        AliasIndex.SkillScan hyp = aliasIndexService.get().scanHypothetical(hypotheticalSkills);
        GeneralScoreEntity gs = generalScoreRepo
                .findFirstByResumeVersionIdOrderByScoredAtDesc(resumeVersionId).orElse(null);

        // 1. Rule score, from the real resume and the parsed skills.
        CompanyScoreService.ScoreOutput out = companyScoreService.compute(ex, jobSkills, flags, scan, hyp,
                gs == null ? null : gs.totalScore);
        double ruleScore = out.total;

        // 2. Semantic layer. Uses the pasted JD as the "job text", so meaning
        // matching sees the advert rather than a posting row that does not exist.
        JobPostingEntity transientJob = new JobPostingEntity();
        transientJob.title = jobTitle;
        transientJob.description = jobDescription;
        SemanticResult semantic = computeSemantic(ex, transientJob, jobSkills, out, hypotheticalSkills);

        // 3. Same blend, same weights, same clamps as a real application.
        HybridScoreService.HybridScore hybrid = hybridScoreService.blend(ruleScore, semantic);
        out.ruleScore = hybrid.ruleScore;
        out.baseScore = hybrid.ruleScore;
        out.semanticScore = hybrid.semanticScore;
        out.semanticAvailable = hybrid.semanticAvailable;
        out.total = hybrid.finalScore;
        out.semantic = semantic;
        out.explanationJson = withSemanticExplanation(out, semantic, hybrid);
        out.recommendations = withSemanticRecommendations(out, semantic, hybrid);
        out.recommendationsJson = writeJson(out.recommendations);
        return out;
    }

    /**
     * Builds the transient job-skill rows the scoring engine needs from a parsed
     * JD. Weights are the project's defaults (1.0 each) because a pasted advert
     * carries no weighting - inventing one would be a new formula.
     */
    public static List<JobSkillEntity> transientJobSkills(List<String> required, List<String> bonus) {
        List<JobSkillEntity> out = new ArrayList<>();
        int i = 0;
        for (String s : required == null ? List.<String>of() : required) {
            if (s == null || s.isBlank()) continue;
            JobSkillEntity js = new JobSkillEntity();
            js.jobId = null;                 // transient: never saved
            js.rawSkillText = s.trim();
            js.normalizedSkillText = com.resumatch.ats.TextNormalizer.skillKey(s);
            js.importance = com.resumatch.common.SkillImportance.MUST_HAVE;
            js.weight = java.math.BigDecimal.ONE;
            out.add(js);
            i++;
        }
        for (String s : bonus == null ? List.<String>of() : bonus) {
            if (s == null || s.isBlank()) continue;
            JobSkillEntity js = new JobSkillEntity();
            js.jobId = null;
            js.rawSkillText = s.trim();
            js.normalizedSkillText = com.resumatch.ats.TextNormalizer.skillKey(s);
            js.importance = com.resumatch.common.SkillImportance.NICE_TO_HAVE;
            js.weight = java.math.BigDecimal.ONE;
            out.add(js);
            i++;
        }
        return out;
    }

    /**
     * Runs the semantic matcher, swallowing every failure. The What-if
     * simulator calls this repeatedly with different hypothetical skills; the
     * resume chunks / job text / skill phrases are identical between runs, so
     * {@code AiService.embedBatch} serves them from its SHA-256 cache and no
     * second embedding request is made (verified by the acceptance run).
     */
    private SemanticResult computeSemantic(ResumeExtractionEntity ex, JobPostingEntity job,
                                           List<JobSkillEntity> jobSkills,
                                           CompanyScoreService.ScoreOutput ruleOut,
                                           List<String> hypotheticalSkills) {
        if (!semanticProperties.isEnabled()) {
            return SemanticResult.unavailable("disabled");
        }
        try {
            java.util.Set<String> exact = new java.util.HashSet<>();
            exact.addAll(ruleOut.matchedSkills);
            exact.addAll(ruleOut.matchedNice);
            if (hypotheticalSkills != null) {
                exact.addAll(hypotheticalSkills); // what-if: hypothetical skills count as exact
            }
            List<SkillQuery> queries = new ArrayList<>();
            for (JobSkillEntity js : jobSkills) {
                queries.add(SkillQuery.of(js.rawSkillText, js.weight, js.importance));
            }
            return semanticMatchService.analyse(ex.extractedText, jobText(job, jobSkills), queries, exact);
        } catch (RuntimeException e) {
            // Defensive: the matcher is designed not to throw, but a score must
            // never fail because of it.
            return SemanticResult.unavailable("error:" + e.getClass().getSimpleName());
        }
    }

    /** Title + description + skill names, capped by the matcher itself. */
    private String jobText(JobPostingEntity job, List<JobSkillEntity> jobSkills) {
        StringBuilder sb = new StringBuilder();
        sb.append(job.title == null ? "" : job.title).append('\n');
        if (job.description != null) {
            sb.append(job.description).append('\n');
        }
        List<String> names = new ArrayList<>();
        for (JobSkillEntity js : jobSkills) {
            if (js.rawSkillText != null) {
                names.add(js.rawSkillText);
            }
        }
        if (!names.isEmpty()) {
            sb.append("Skills: ").append(String.join(", ", names));
        }
        return sb.toString();
    }

    /** Adds a "semantic" block + hybrid weights to the existing explanation JSON. */
    @SuppressWarnings("unchecked")
    private String withSemanticExplanation(CompanyScoreService.ScoreOutput out, SemanticResult semantic,
                                           HybridScoreService.HybridScore hybrid) {
        try {
            Map<String, Object> explanation = json.readValue(
                    out.explanationJson == null || out.explanationJson.isBlank() ? "{}" : out.explanationJson,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
            Map<String, Object> block = new LinkedHashMap<>();
            block.put("available", hybrid.semanticAvailable);
            block.put("ruleScore", hybrid.ruleScore);
            block.put("hybridScore", hybrid.finalScore);
            block.put("weights", Map.of(
                    "hybridWeight", semanticProperties.getHybridWeight(),
                    "docWeight", semanticProperties.getDocWeight(),
                    "coverageWeight", semanticProperties.getCoverageWeight(),
                    "floor", semanticProperties.getFloor(),
                    "ceil", semanticProperties.getCeil(),
                    "candidateThreshold", semanticProperties.getCandidateThreshold(),
                    "semanticCredit", semanticProperties.getSemanticCredit()));
            if (semantic != null) {
                block.put("unavailableReason", semantic.unavailableReason);
                block.put("docSimilarityRaw", semantic.docSimilarityRaw);
                block.put("docSimilarityMeanPool", semantic.docSimilarityMeanPool);
                block.put("docTopK", semantic.docTopK);
                block.put("docSimilarityScaled", semantic.docSimilarityScaled);
                block.put("skillCoverage", semantic.skillCoverage);
                block.put("semanticScore", semantic.semanticScore);
                block.put("chatProvider", aiService.activeChatProviderName());
                block.put("embeddingProvider", aiService.embeddingProviderName());
                List<Map<String, Object>> matches = new ArrayList<>();
                for (SemanticResult.SemanticMatch m : semantic.matches == null
                        ? List.<SemanticResult.SemanticMatch>of() : semantic.matches) {
                    Map<String, Object> mm = new LinkedHashMap<>();
                    mm.put("skill", m.skill);
                    mm.put("importance", m.importance == null ? null : m.importance.name());
                    mm.put("cosine", Math.round(m.cosine * 1000.0) / 1000.0);
                    // Snippet is the quote the model copied from the resume,
                    // never the opening of the chunk it came from.
                    mm.put("snippet", m.snippet);
                    mm.put("verified", m.verified);
                    matches.add(mm);
                }
                block.put("matches", matches);
            }
            explanation.put("semantic", block);
            return json.writeValueAsString(explanation);
        } catch (Exception e) {
            return out.explanationJson; // never lose the rule explanation over this
        }
    }

    /** The two "you probably have this, add the keyword" lines. Display only. */
    private List<String> withSemanticRecommendations(CompanyScoreService.ScoreOutput out, SemanticResult semantic,
                                                     HybridScoreService.HybridScore hybrid) {
        List<String> recs = new ArrayList<>(out.recommendations == null ? List.of() : out.recommendations);
        if (semantic != null && semantic.available && semantic.matches != null) {
            for (SemanticResult.SemanticMatch m : semantic.matches) {
                if (m.skill == null) {
                    continue;
                }
                String quote = m.snippet == null || m.snippet.isBlank() ? "see your resume section" : m.snippet;
                recs.add("Your resume suggests experience with " + m.skill + " (\"" + quote
                        + "\"). Add the exact keyword '" + m.skill + "' so ATS systems can detect it.");
            }
        }
        return recs;
    }

    private String writeJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception e) {
            return "[]";
        }
    }

    /**
     * Recomputes and stores ONE application's score.
     *
     * <p>Idempotent by application: if a row already exists it is updated in
     * place rather than appended. The table has a unique key on application_id
     * (the What-if incident in Phase 2c), so a second insert would fail anyway -
     * updating is what lets the "Refresh my scores" button run safely twice.</p>
     *
     * <p>{@code aiNote} records why the semantic half is missing, when it is.
     * It is display-only text and never influences the number.</p>
     */
    @Transactional
    public CompanyScoreService.ScoreOutput computeAndStoreCompanyScore(ApplicationEntity app,
                                                                       ResumeExtractionEntity ex,
                                                                       List<String> hypotheticalSkills) {
        CompanyScoreService.ScoreOutput out = computeCompanyScore(app, ex, hypotheticalSkills);
        GeneralScoreEntity gs = generalScoreRepo.findFirstByResumeVersionIdOrderByScoredAtDesc(app.resumeVersionId).orElse(null);

        CompanyScoreEntity cs = companyScoreRepo.findFirstByApplicationIdOrderByComputedAtDesc(app.id)
                .orElseGet(CompanyScoreEntity::new);
        cs.applicationId = app.id;
        cs.generalScoreId = gs == null ? null : gs.id;
        cs.totalScore = out.total;
        cs.ruleScore = out.ruleScore;
        cs.semanticScore = out.semanticScore;
        cs.semanticAvailable = out.semanticAvailable;
        cs.baseScore = out.baseScore;
        cs.scoringVersion = CompanyScoreService.SCORING_VERSION;
        cs.computedAt = Instant.now();
        cs.mustHaveScore = out.mustHave;
        cs.niceToHaveScore = out.niceToHave;
        cs.experienceScore = out.experience;
        cs.educationScore = out.education;
        cs.formattingScore = out.formatting;
        cs.matchedSkillsJson = out.matchedSkillsJson;
        cs.missingSkillsJson = out.missingSkillsJson;
        cs.legacyRecommendationsJson = out.recommendationsJson;
        cs.explanationJson = out.explanationJson;
        applyDisplayFields(cs, out, app);
        companyScoreRepo.save(cs);
        return out;
    }

    /**
     * Fills the Phase 2e display columns from the freshly computed output. No
     * number here is recomputed: the lists are derived from what the engine
     * already matched, and the AI note only restates why it was unavailable.
     */
    private void applyDisplayFields(CompanyScoreEntity cs, CompanyScoreService.ScoreOutput out,
                                    ApplicationEntity app) {
        try {
            List<JobSkillEntity> jobSkills = jobSkillRepo.findByJobId(app.jobId);
            String companyName = null;
            JobPostingEntity job = jobRepo.findById(app.jobId).orElse(null);
            if (job != null && job.companyId != null) {
                companyName = companyRepo.findById(job.companyId)
                        .map(c -> c.companyName).orElse(null);
            }
            ScoreDisplay.JobFacts facts = ScoreDisplay.factsOf(jobSkills, cs, companyName);
            List<ScoreDisplay.AiSkill> aiSkills = ScoreDisplay.aiSkillsOf(cs);
            cs.aiSkillsJson = writeJson(aiSkills);
            cs.recommendationsJson = writeJson(ScoreDisplay.recommendations(facts, aiSkills, null));
            cs.aiNote = aiNote(out);
        } catch (RuntimeException e) {
            // Display data must never cost a score. Fall back to the engine's own
            // lists, which is exactly what the page used before Phase 2e.
            cs.recommendationsJson = out.recommendationsJson;
            cs.aiNote = null;
        }
    }

    /** Plain-language reason the AI half is missing, or null when it ran. */
    private static String aiNote(CompanyScoreService.ScoreOutput out) {
        if (out.semanticAvailable) {
            return null;
        }
        if (out.semantic instanceof SemanticResult sr && sr.unavailableReason != null) {
            return switch (sr.unavailableReason) {
                case "disabled" -> null; // switched off on purpose: not a note-worthy fault
                case "no-provider" -> "AI check unavailable, score uses keywords only.";
                case "embed-failed" -> "AI check unavailable, score uses keywords only.";
                default -> "AI check unavailable, score uses keywords only.";
            };
        }
        return "AI check unavailable, score uses keywords only.";
    }

    @Transactional
    public ApplicationEntity updateStatus(UserEntity actor, Long applicationId, ApplicationStatus newStatus, String notes) {
        ApplicationEntity app = appRepo.findById(applicationId).orElseThrow(() -> new java.util.NoSuchElementException("Application not found"));
        JobPostingEntity job = jobRepo.findById(app.jobId).orElseThrow();
        if (!job.recruiterId.equals(actor.id) && !"ADMIN".equals(actor.role.name()))
            throw new SecurityException("Not your job's application");
        ApplicationStatus old = app.status;
        app.status = newStatus;
        app.statusUpdatedAt = Instant.now();
        appRepo.save(app);
        ApplicationStatusHistoryEntity h = new ApplicationStatusHistoryEntity();
        h.applicationId = app.id;
        h.oldStatus = old.name();
        h.newStatus = newStatus.name();
        h.changedByUserId = actor.id;
        h.notes = notes;
        historyRepo.save(h);

        UserEntity seeker = userRepo.findById(app.seekerId).orElse(null);
        if (seeker != null) {
            email.send(seeker.id, "Application status updated",
                    "Your application for '" + job.title + "' is now " + newStatus.name() + ".");
        }
        return app;
    }

    /**
     * Bulk update status for a job based on a score threshold. Returns the
     * number of applications that were actually transitioned (skips those
     * already in the target status to keep audit history clean).
     */
    @Transactional
    public Map<String, Object> bulkUpdateByScore(UserEntity actor, Long jobId, double minScore,
                                                 double maxScore, ApplicationStatus newStatus) {
        JobPostingEntity job = jobRepo.findById(jobId).orElseThrow();
        if (!job.recruiterId.equals(actor.id) && !"ADMIN".equals(actor.role.name()))
            throw new SecurityException("Not your job");
        var apps = appRepo.findByJobIdOrderByAppliedAtDesc(jobId);
        int updated = 0;
        for (var a : apps) {
            var cs = companyScoreRepo.findFirstByApplicationIdOrderByComputedAtDesc(a.id).orElse(null);
            if (cs == null) continue;
            if (cs.totalScore >= minScore && cs.totalScore <= maxScore && a.status != newStatus) {
                updateStatus(actor, a.id, newStatus, "Bulk action: score in [" + minScore + ", " + maxScore + "]");
                updated++;
            }
        }
        return Map.of("updated", updated, "target", newStatus.name(), "jobId", jobId);
    }
}
