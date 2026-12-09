package com.resumatch.jd;

import com.resumatch.applications.ApplicationService;
import com.resumatch.applications.ScoreDisplay;
import com.resumatch.ats.CompanyScoreEntity;
import com.resumatch.ats.CompanyScoreService;
import com.resumatch.jobs.JobSkillEntity;
import com.resumatch.resume.ResumeEntity;
import com.resumatch.resume.ResumeExtractionEntity;
import com.resumatch.resume.ResumeExtractionRepository;
import com.resumatch.resume.ResumeRepository;
import com.resumatch.resume.ResumeVersionEntity;
import com.resumatch.resume.ResumeVersionRepository;
import com.resumatch.semantic.SemanticProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * "Check a job": score the seeker's current resume against a pasted job
 * description, without creating an application.
 *
 * <p>Everything about the number comes from the existing engine. This class only
 * assembles the inputs (a resume, a list of skills a parser read out of the
 * text), calls the same hybrid path an application takes, and shapes the answer
 * with the same display builder the My Scores page uses. It writes nothing to
 * jobs, applications or company_scores; the only row it ever creates is one
 * {@code jd_checks} line recording that the check happened.</p>
 */
@Service
public class JdCheckService {

    private static final Logger log = LoggerFactory.getLogger(JdCheckService.class);

    /** Defaults; the running values come from resumatch.jd.* so config wins. */
    public static final int MIN_JD_CHARS = 80;
    public static final int MAX_JD_CHARS = 8000;
    /** Rows kept per seeker; older ones are deleted on insert. */
    public static final int MAX_HISTORY = 20;
    /** Rows the history endpoint returns. */
    public static final int HISTORY_PAGE = 10;

    private final ResumeRepository resumeRepo;
    private final ResumeVersionRepository versionRepo;
    private final ResumeExtractionRepository extractionRepo;
    private final JdParserService parserService;
    private final ApplicationService applicationService;
    private final JdCheckRepository checkRepo;
    private final SemanticProperties semanticProperties;

    /** Live limits, from configuration. The constants above are the defaults. */
    private int minJdChars = MIN_JD_CHARS;
    private int maxJdChars = MAX_JD_CHARS;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setJdLimits(
            @org.springframework.beans.factory.annotation.Value("${resumatch.jd.min-chars:80}")
            int minChars,
            @org.springframework.beans.factory.annotation.Value("${resumatch.jd.max-chars:8000}")
            int maxChars) {
        this.minJdChars = Math.max(1, minChars);
        this.maxJdChars = Math.max(this.minJdChars, maxChars);
    }

    /** The configured limits, for the page's counter and the error messages. */
    public int maxJdChars() {
        return maxJdChars;
    }

    public JdCheckService(ResumeRepository resumeRepo,
                          ResumeVersionRepository versionRepo,
                          ResumeExtractionRepository extractionRepo,
                          JdParserService parserService,
                          ApplicationService applicationService,
                          JdCheckRepository checkRepo,
                          SemanticProperties semanticProperties) {
        this.resumeRepo = resumeRepo;
        this.versionRepo = versionRepo;
        this.extractionRepo = extractionRepo;
        this.parserService = parserService;
        this.applicationService = applicationService;
        this.checkRepo = checkRepo;
        this.semanticProperties = semanticProperties;
    }

    // ------------------------------------------------------------- validation

    /** Thrown for anything the seeker can fix by editing the form. */
    public static class BadRequest extends RuntimeException {
        public BadRequest(String message) {
            super(message);
        }
    }

    /** Validation against the configured limits on this instance. */
    public String validateConfigured(String jdText) {
        String problem = checkLength(jdText, minJdChars, maxJdChars);
        return problem;
    }

    /** Validation against the defaults; the form and the tests both use it. */
    public static String validateJdText(String jdText) {
        return checkLength(jdText, MIN_JD_CHARS, MAX_JD_CHARS);
    }

    private static String checkLength(String jdText, int minChars, int maxChars) {
        if (jdText == null || jdText.isBlank()) {
            return "Paste the job description first.";
        }
        String trimmed = jdText.trim();
        if (trimmed.length() < minChars) {
            return "That is too short to be a job description. Paste at least "
                    + minChars + " characters.";
        }
        if (trimmed.length() > maxChars) {
            return "That is too long. Paste at most " + maxChars
                    + " characters (you have " + trimmed.length() + ").";
        }
        return null;
    }

    // ---------------------------------------------------------------- inputs

    /** The things the page says about the resume it scored against. */
    public record ResumeContext(ResumeExtractionEntity extraction, String fileName, String uploadedAt) {
    }

    /** The seeker's current resume text, or null when they have not uploaded one. */
    public ResumeExtractionEntity currentResume(Long seekerId) {
        ResumeContext ctx = currentResumeContext(seekerId);
        return ctx == null ? null : ctx.extraction();
    }

    /**
     * The current resume, plus the file name and upload date the result page
     * shows. Everything here already exists in the database - nothing is invented.
     * Returns null when the seeker has no resume at all.
     */
    public ResumeContext currentResumeContext(Long seekerId) {
        ResumeEntity resume = resumeRepo.findFirstBySeekerId(seekerId).orElse(null);
        if (resume == null) {
            return null;
        }
        ResumeVersionEntity version = versionRepo.findFirstByResumeIdOrderByVersionNumberDesc(resume.id)
                .orElse(null);
        if (version == null) {
            return null;
        }
        ResumeExtractionEntity ex = extractionRepo
                .findFirstByResumeVersionIdOrderByCreatedAtDesc(version.id).orElse(null);
        if (ex == null) {
            return null;
        }
        String uploadedAt = version.uploadedAt == null ? null : version.uploadedAt.toString();
        return new ResumeContext(ex, displayFileName(version.originalFileName), uploadedAt);
    }

    /**
     * The file name as a person wrote it.
     *
     * <p>Demo rows (and the storage-safe name written by the seeder) carry a
     * leading {@code System.currentTimeMillis()_} prefix so two uploads of
     * "resume.pdf" cannot collide on disk. That number is storage plumbing, not
     * information, and showing it back to the seeker looks like a bug.</p>
     */
    static String displayFileName(String stored) {
        if (stored == null || stored.isBlank()) {
            return null;
        }
        String name = stored.trim();
        int underscore = name.indexOf('_');
        // Epoch milliseconds are 13 digits; 10 is a generous floor. A four-digit
        // year ("2025_cv.pdf") is part of the name, not plumbing.
        if (underscore >= 10 && underscore <= 20) {
            String prefix = name.substring(0, underscore);
            boolean allDigits = !prefix.isEmpty();
            for (int i = 0; i < prefix.length(); i++) {
                if (!Character.isDigit(prefix.charAt(i))) { allDigits = false; break; }
            }
            if (allDigits) {
                String rest = name.substring(underscore + 1).replace('_', ' ');
                if (!rest.isBlank()) {
                    return rest;
                }
            }
        }
        return name;
    }

    // ----------------------------------------------------------------- check

    /** Everything one check produced: the display block, what we read, and the row. */
    public record CheckResult(Map<String, Object> display,
                              Map<String, Object> extracted,
                              Map<String, Object> score,
                              Long checkId,
                              Map<String, Object> resume) {
        /** Convenience for callers that do not care about the resume block. */
        public CheckResult(Map<String, Object> display, Map<String, Object> extracted,
                           Map<String, Object> score, Long checkId) {
            this(display, extracted, score, checkId, Map.of());
        }
    }

    /**
     * Runs one check.
     *
     * @param overridesRequired when non-null, these replace the parsed required
     *                          list (the "remove a chip and re-score" flow);
     *                          passing either list skips parsing entirely.
     */
    @Transactional
    public CheckResult check(Long seekerId, String jdText, String title, String company,
                             List<String> overridesRequired, List<String> overridesBonus) {
        String problem = validateConfigured(jdText);
        if (problem != null) {
            throw new BadRequest(problem);
        }
        ResumeContext resumeContext = currentResumeContext(seekerId);
        if (resumeContext == null) {
            throw new BadRequest("Upload your resume first");
        }
        ResumeExtractionEntity ex = resumeContext.extraction();

        // ---- 1. what does this job ask for? ----
        boolean overridden = overridesRequired != null || overridesBonus != null;
        ParsedJob parsed;
        if (overridden) {
            // The seeker edited the chips by hand, so there is nothing to parse
            // and no AI call to make. Their list is the truth for this run.
            //
            // Title and company are taken from THIS request only. An earlier
            // check's title must never leak into a re-score: the description may
            // have been replaced, and history would then show the wrong job.
            parsed = new ParsedJob();
            parsed.title = blankToNull(title);
            parsed.company = blankToNull(company);
            parsed.requiredSkills = clean(overridesRequired);
            parsed.bonusSkills = clean(overridesBonus);
            parsed.parseMethod = "manual";
            parsed.minYearsExperience = null;
            parsed.educationLevel = null;
            parsed.warnings = new ArrayList<>();
            parsed.sanitise();
        } else {
            parsed = parserService.parse(jdText, title, company);
            // The parser may fill a title from the advert; the field the seeker
            // typed is more specific, so it wins.
            String typed = blankToNull(title);
            if (typed != null && parsed != null) {
                parsed.title = typed;
            }
            String typedCompany = blankToNull(company);
            if (parsed != null) {
                // An empty company field means "no company" for THIS run; it must
                // not fall back to whatever an earlier request used.
                parsed.company = typedCompany;
            }
        }
        if (parsed.title == null) {
            // Better a title the seeker recognises than "Untitled job" four times
            // in a row: the first line of an advert is almost always its name.
            // Always derived from the CURRENT text, so a re-score cannot inherit
            // the previous description's title.
            parsed.title = titleFromText(jdText);
        }
        if (parsed.company != null && parsed.company.isBlank()) {
            parsed.company = null;
        }

        // A job description with no skill we recognise cannot be scored in any
        // meaningful way. The rule engine gives full marks to a must-have list
        // that does not exist, so a bakery advert would come back as "Good
        // match" for a Java engineer. Rather than publish that number, ask the
        // reader to add the skills by hand - the page turns straight into the
        // chip editor, and no scoring formula has to change.
        // (A manual run is exempt: removing every chip is an explicit request to
        // score against nothing, not a parsing failure.)
        if (!overridden && parsed.requiredSkills.isEmpty() && parsed.bonusSkills.isEmpty()) {
            throw new BadRequest("We could not find any skills we recognise in this job "
                    + "description. Add the ones that matter below and we will score it "
                    + "against your resume.");
        }

        // ---- 2. score it, writing nothing ----
        List<JobSkillEntity> jobSkills = ApplicationService.transientJobSkills(
                parsed.requiredSkills, parsed.bonusSkills);
        CompanyScoreService.ScoreOutput out = applicationService.computeScoreForPastedJob(
                ex, ex.resumeVersionId, parsed.title, jdText, jobSkills, List.of());

        // ---- 3. shape it exactly like a stored score ----
        CompanyScoreEntity transientRow = ScoreDisplay.transientRow(out);
        Map<String, Object> display = ScoreDisplay.view(transientRow, null, jobSkills,
                parsed.company, CompanyScoreService.SCORING_VERSION,
                semanticProperties.getHybridWeight());
        display.put("companyName", parsed.company);
        // A pasted job has no "older version": it was just computed.
        display.put("stale", false);
        display.put("aiNote", out.semanticAvailable ? null
                : "AI check unavailable, score uses keywords only.");

        Map<String, Object> extracted = new LinkedHashMap<>();
        extracted.put("requiredSkills", parsed.requiredSkills);
        extracted.put("bonusSkills", parsed.bonusSkills);
        extracted.put("minYears", parsed.minYearsExperience);
        extracted.put("education", parsed.educationLevel);
        extracted.put("parseMethod", parsed.parseMethod);
        extracted.put("warnings", parsed.warnings);
        // Whether an AI was even available for this run. The page uses it to tell
        // "the AI was busy" apart from "there is no AI here", which are different
        // things to say and lead to different next steps.
        extracted.put("aiConfigured", parserService != null && parserService.aiInUse());

        // ---- 3b. what this was scored against ----
        // Every value here already existed; the page only ever had the score.
        Map<String, Object> resume = new LinkedHashMap<>();
        resume.put("fileName", resumeContext.fileName());
        resume.put("uploadedAt", resumeContext.uploadedAt());
        resume.put("resumeVersionId", ex.resumeVersionId);

        // ---- 4. plain fields the page needs to draw the same panels ----
        // Same names the My Scores endpoint uses, so /js/score-view.js can be
        // handed either payload without a second code path.
        Map<String, Object> score = new LinkedHashMap<>();
        score.put("totalScore", out.total);
        score.put("ruleScore", out.ruleScore);
        score.put("semanticScore", out.semanticScore);
        score.put("semanticAvailable", out.semanticAvailable);
        score.put("explanation", out.explanationJson);
        score.put("matchedSkills", parseJsonMap(out.matchedSkillsJson));
        score.put("missingSkills", parseJsonMap(out.missingSkillsJson));

        // ---- 5. record that it happened (and nothing else) ----
        JdCheckEntity row = record(seekerId, jdText, parsed, out.total);

        return new CheckResult(display, extracted, score, row == null ? null : row.id, resume);
    }

    // --------------------------------------------------------------- history

    /** The last few checks for this seeker, newest first. */
    public List<Map<String, Object>> history(Long seekerId) {
        List<JdCheckEntity> rows = checkRepo.findBySeekerIdOrderByCreatedAtDescIdDesc(seekerId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (JdCheckEntity r : rows) {
            if (out.size() >= HISTORY_PAGE) {
                break;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("title", r.title);
            m.put("company", r.company);
            m.put("score", r.finalScore);
            m.put("label", r.label);
            m.put("createdAt", r.createdAt);
            out.add(m);
        }
        return out;
    }

    /**
     * Writes one history row and trims the seeker back to {@link #MAX_HISTORY}.
     * Kept deliberately boring: no JD text, no resume text, no skill lists.
     */
    JdCheckEntity record(Long seekerId, String jdText, ParsedJob parsed, double total) {
        try {
            JdCheckEntity row = new JdCheckEntity();
            row.seekerId = seekerId;
            row.title = truncate(parsed.title, 200);
            row.company = truncate(parsed.company, 200);
            row.jdHash = JdParseCache.sha256(jdText == null ? "" : jdText);
            row.finalScore = total;
            row.label = ScoreDisplay.label(total);
            row.createdAt = java.time.Instant.now();
            checkRepo.save(row);

            List<JdCheckEntity> all = checkRepo.findBySeekerIdOrderByCreatedAtDescIdDesc(seekerId);
            if (all.size() > MAX_HISTORY) {
                List<Long> keep = new ArrayList<>();
                for (int i = 0; i < MAX_HISTORY && i < all.size(); i++) {
                    keep.add(all.get(i).id);
                }
                checkRepo.deleteBySeekerIdAndIdNotIn(seekerId, keep);
            }
            return row;
        } catch (RuntimeException e) {
            // History is a convenience. A scoring answer must never fail because
            // the bookkeeping row could not be written.
            log.warn("jd: could not record check history ({})", e.getClass().getSimpleName());
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseJsonMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readValue(json, Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static List<String> clean(List<String> in) {
        List<String> out = new ArrayList<>();
        if (in == null) {
            return out;
        }
        for (String s : in) {
            if (s != null && !s.isBlank()) {
                out.add(s.trim());
            }
        }
        return out;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    /**
     * The first non-empty line of the description, cleaned up and shortened.
     *
     * <p>Pasted adverts almost always start with the job title, so this is what
     * the seeker would have typed anyway. Falls back to {@link ParsedJob#UNTITLED}
     * only when the text has no usable line at all.</p>
     */
    public static String titleFromText(String jdText) {
        if (jdText == null) {
            return ParsedJob.UNTITLED;
        }
        for (String raw : jdText.split("\\r?\\n")) {
            String line = raw == null ? "" : raw.trim();
            // Markdown hashes, bullets and stray separators are not titles.
            line = line.replaceFirst("^[#>*\\-\\s]+", "").trim();
            if (line.isEmpty()) {
                continue;
            }
            return line.length() <= ParsedJob.TITLE_FROM_TEXT_MAX
                    ? line
                    : line.substring(0, ParsedJob.TITLE_FROM_TEXT_MAX).trim();
        }
        return ParsedJob.UNTITLED;
    }
}
