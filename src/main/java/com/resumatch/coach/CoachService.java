package com.resumatch.coach;

import com.resumatch.applications.ApplicationEntity;
import com.resumatch.applications.ApplicationRepository;
import com.resumatch.jd.JdCheckService;
import com.resumatch.jd.JdParserService;
import com.resumatch.jd.ParsedJob;
import com.resumatch.jobs.JobPostingEntity;
import com.resumatch.jobs.JobPostingRepository;
import com.resumatch.jobs.JobSkillEntity;
import com.resumatch.jobs.JobSkillRepository;
import com.resumatch.resume.ResumeExtractionEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;

/**
 * "Coaching your resume": one resume in, some honest advice out.
 *
 * <p>The order of work is the design:</p>
 * <ol>
 *   <li><b>Read the seeker's current resume.</b> No resume means a 400 with the
 *       sentence the page shows next to the upload link.</li>
 *   <li><b>Work out the target</b>, if there is one: one of the seeker's own
 *       applications (looked up through their own list, so somebody else's id
 *       matches nothing and answers 404), or pasted text capped at the same
 *       limit "Check a job" uses.</li>
 *   <li><b>Rule coach first</b> - always, even when the AI will run. It is the
 *       fallback, and its findings are the AI's starting point.</li>
 *   <li><b>Cache check</b>, keyed by a hash of resume + target. A repeat of the
 *       same question returns the same advice without a second AI call.</li>
 *   <li><b>AI on top</b>, through the budgeted path, validated and merged. Any
 *       failure returns step 3's answer with {@code source="rules"}.</li>
 * </ol>
 *
 * <p>It writes nothing. Not the resume, not the advice, not a row recording
 * either. The only shared state it touches is the in-memory cache and the
 * in-memory rate limiter, and both disappear on restart.</p>
 */
@Service
public class CoachService {

    private static final Logger log = LoggerFactory.getLogger(CoachService.class);

    /** Defaults; the running values come from resumatch.coach.* so configuration wins. */
    public static final int MIN_RESUME_CHARS = 80;
    public static final int MAX_RESUME_CHARS = 30_000;
    /** Runs per seeker per hour, matching the controller's default property. */
    public static final int MAX_RUNS_DEFAULT = 6;

    /** The sentinel for "no target chosen". */
    public static final String TARGET_GENERAL = "general";
    public static final String TARGET_APPLICATION = "application";
    public static final String TARGET_PASTE = "paste";

    private final JdCheckService jdCheckService;
    private final JdParserService parserService;
    private final ApplicationRepository appRepo;
    private final JobPostingRepository jobRepo;
    private final JobSkillRepository jobSkillRepo;
    private final RuleCoach ruleCoach;
    private final CoachAiService coachAi;
    private final CoachCache cache;

    /** Live limits, from configuration. */
    private int minResumeChars = MIN_RESUME_CHARS;
    private int maxResumeChars = MAX_RESUME_CHARS;

    @Value("${resumatch.coach.cache-entries:100}")
    private int cacheEntries = CoachCache.DEFAULT_MAX_ENTRIES;

    @org.springframework.beans.factory.annotation.Autowired
    public CoachService(JdCheckService jdCheckService,
                        JdParserService parserService,
                        ApplicationRepository appRepo,
                        JobPostingRepository jobRepo,
                        JobSkillRepository jobSkillRepo,
                        RuleCoach ruleCoach,
                        CoachAiService coachAi) {
        this(jdCheckService, parserService, appRepo, jobRepo, jobSkillRepo, ruleCoach, coachAi,
                new CoachCache());
    }

    /** Visible for tests: supply the cache so it can be inspected. */
    public CoachService(JdCheckService jdCheckService,
                        JdParserService parserService,
                        ApplicationRepository appRepo,
                        JobPostingRepository jobRepo,
                        JobSkillRepository jobSkillRepo,
                        RuleCoach ruleCoach,
                        CoachAiService coachAi,
                        CoachCache cache) {
        this.jdCheckService = jdCheckService;
        this.parserService = parserService;
        this.appRepo = appRepo;
        this.jobRepo = jobRepo;
        this.jobSkillRepo = jobSkillRepo;
        this.ruleCoach = ruleCoach;
        this.coachAi = coachAi;
        this.cache = cache == null ? new CoachCache() : cache;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setCoachLimits(
            @Value("${resumatch.coach.min-resume-chars:80}") int minChars,
            @Value("${resumatch.coach.max-resume-chars:30000}") int maxChars) {
        this.minResumeChars = Math.max(1, minChars);
        this.maxResumeChars = Math.max(this.minResumeChars, maxChars);
    }

    // ------------------------------------------------------------- validation

    /** Thrown for anything the seeker can fix by changing the request. */
    public static class BadRequest extends RuntimeException {
        public BadRequest(String message) {
            super(message);
        }
    }

    /** Thrown when the target asked for is not the seeker's. Maps to 404. */
    public static class NotFound extends RuntimeException {
        public NotFound(String message) {
            super(message);
        }
    }

    public int maxResumeChars() {
        return maxResumeChars;
    }

    // ------------------------------------------------------------------ inputs

    /**
     * What the run is tuned to: a kind, the text to read, and what to call it on
     * the page. A plain class rather than a record because the title is filled in
     * after parsing, and threading a copy back through three call sites would add
     * a failure mode for no benefit.
     */
    public static class Target {
        public final String kind;
        public final String jdText;
        public String title;

        public Target(String kind, String jdText, String title) {
            this.kind = kind;
            this.jdText = jdText;
            this.title = title;
        }

        public String kind() {
            return kind;
        }

        public String jdText() {
            return jdText;
        }

        public String title() {
            return title;
        }

        public static Target general() {
            return new Target(TARGET_GENERAL, null, null);
        }
    }

    /** Resolves pasted text (or nothing) into a target, enforcing the JD cap. */
    public Target resolveTarget(Long seekerId, String applicationId, String targetMode,
                                String jdText) {
        if (jdText != null && !jdText.isBlank()) {
            // Same character rule as "Check a job", from the same class, so the
            // two pages can never disagree about what is too short or too long.
            String problem = jdCheckService.validateConfigured(jdText);
            if (problem != null) {
                throw new BadRequest(problem);
            }
            // A pasted advert has no title field, so it is named the way Check a
            // job names it: the first non-empty line. Done here, at creation, so
            // the title exists before anything renders.
            return new Target(TARGET_PASTE, jdText,
                    JdCheckService.titleFromText(jdText));
        }
        if (targetMode != null && !targetMode.isBlank() && !TARGET_GENERAL.equals(targetMode)) {
            // "application" without an id, or a mode we do not know: treat as
            // general rather than answering 500 for a missing dropdown value.
            log.debug("coach: unknown target mode '{}', using general advice", targetMode);
        }
        return Target.general();
    }

    /**
     * Parses the job side of a target. For a stored job, the skills the recruiter
     * attached are the truth; for pasted text, the same parser "Check a job" uses
     * runs, so the two features cannot disagree about what a job asks for.
     */
    public ParsedJob parseTarget(Target target, ApplicationEntity app) {
        if (target == null || target.jdText() == null) {
            return null;
        }
        try {
            ParsedJob parsed;
            if (TARGET_APPLICATION.equals(target.kind()) && app != null) {
                parsed = new ParsedJob();
                parsed.title = target.title();
                List<JobSkillEntity> skills = jobSkillRepo.findByJobId(app.jobId);
                for (JobSkillEntity s : skills) {
                    if (s.rawSkillText == null || s.rawSkillText.isBlank()) {
                        continue;
                    }
                    if (s.importance == com.resumatch.common.SkillImportance.NICE_TO_HAVE) {
                        parsed.bonusSkills.add(s.rawSkillText.trim());
                    } else {
                        parsed.requiredSkills.add(s.rawSkillText.trim());
                    }
                }
                parsed.parseMethod = "stored";
                if (parsed.requiredSkills.isEmpty() && parsed.bonusSkills.isEmpty()) {
                    // A stored job with no skill rows still has a description.
                    parsed = parserService.parse(target.jdText(), target.title(), null);
                }
                return parsed.sanitise();
            }
            return parserService.parse(target.jdText(), target.title(), null);
        } catch (RuntimeException e) {
            // Parsing is best-effort here: a coach run without a target parse is
            // still a useful coach run.
            log.warn("coach: could not parse the target job ({}), coaching without one",
                    e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * A pasted description has no title of its own: the parser leaves the field
     * empty unless one is passed. Without this the page would say "tuned to: the
     * job you picked", which tells the seeker nothing.
     *
     * <p>Uses the same first-line rule "Check a job" uses, so both features name
     * the same advert the same way. A title typed in the future would win; today
     * there is no field for one, and inventing one is not this phase's job.</p>
     */
    private void fillInPastedTitle(Target target) {
        if (target == null || !TARGET_PASTE.equals(target.kind())) {
            return;
        }
        if (target.title != null && !target.title.isBlank()) {
            return;
        }
        target.title = JdCheckService.titleFromText(target.jdText());
    }



    // -------------------------------------------------------------------- run

    /** Everything a run needs, so the controller can resolve before rate limiting. */
    public record Prepared(JdCheckService.ResumeContext resume, Target target,
                           ApplicationEntity application) {
    }

    /** Step 1 and 2: find the resume and resolve the target. Throws BadRequest/NotFound. */
    public Prepared prepare(Long seekerId, String applicationId, String targetMode,
                            String jdText) {
        JdCheckService.ResumeContext ctx = jdCheckService.currentResumeContext(seekerId);
        if (ctx == null || ctx.extraction() == null) {
            throw new BadRequest("Upload your resume first — there is nothing to coach yet.");
        }
        String text = ctx.extraction().extractedText;
        if (text == null || text.isBlank()) {
            throw new BadRequest("We could not read any text in your resume. Try uploading a "
                    + "PDF with selectable text, or a .txt or .docx file.");
        }
        if (text.trim().length() < minResumeChars) {
            throw new BadRequest("That resume is too short to coach. Upload one with at least "
                    + minResumeChars + " characters of text.");
        }
        ApplicationEntity app = null;
        Target target;
        if (applicationId != null && !applicationId.isBlank() && jdText != null && !jdText.isBlank()) {
            throw new BadRequest("Pick one target: an applied job, or a job you paste — not both.");
        }
        if (applicationId != null && !applicationId.isBlank()) {
            Long id;
            try {
                id = Long.valueOf(applicationId.trim());
            } catch (NumberFormatException e) {
                throw new NotFound("That application was not found.");
            }
            // Scoped through the seeker's own list: somebody else's id is simply
            // not in it, so it can be neither used nor discovered.
            for (ApplicationEntity candidate : appRepo.findBySeekerIdOrderByAppliedAtDesc(seekerId)) {
                if (candidate.id.equals(id)) {
                    app = candidate;
                    break;
                }
            }
            if (app == null) {
                throw new NotFound("That application was not found.");
            }
            JobPostingEntity job = jobRepo.findById(app.jobId).orElse(null);
            String title = job == null ? "an applied job" : job.title;
            String body = job == null ? null : job.description;
            if (body == null || body.isBlank()) {
                throw new BadRequest("That job has no description to coach against. "
                        + "Paste one instead.");
            }
            target = new Target(TARGET_APPLICATION, body, title);
        } else {
            target = resolveTarget(seekerId, null, targetMode, jdText);
        }
        return new Prepared(ctx, target, app);
    }

    /**
     * Step 3 to 5: rule coach, cache, AI. Never throws for an AI problem.
     */
    public CoachResult coach(Prepared prepared) {
        ResumeExtractionEntity ex = prepared.resume().extraction();
        String resumeText = ex.extractedText == null ? "" : ex.extractedText;
        ParsedJob jobParse = parseTarget(prepared.target(), prepared.application());

        // ---- rule coach first: finished before any network call goes out ----
        RuleCoach.Input in = RuleCoach.Input.of(resumeText);
        in.resumeFileName = prepared.resume().fileName();
        String title = prepared.target() == null ? null : prepared.target().title();
        if (jobParse != null) {
            if (title == null || title.isBlank()) {
                title = jobParse.title;
            }
            in.target(jobParse, title == null || title.isBlank() ? "the job you picked" : title);
        }
        CoachResult ruled = ruleCoach.coach(in);

        // ---- cache: the same resume and the same target are the same question ----
        String targetText = targetCacheText(prepared.target(), jobParse);
        CoachResult cached = cache.get(resumeText, targetText);
        if (cached != null) {
            log.debug("coach: cache hit");
            // The file name and the target label are facts about this request, not
            // about the advice, so they are refreshed rather than replayed.
            cached.resumeFileName = prepared.resume().fileName();
            cached.targetTitle = ruled.targetTitle;
            cached.generatedAt = java.time.Instant.now();
            return cached;
        }

        CoachResult out = coachAi == null ? ruled : coachAi.coach(ruled, resumeText, jobParse);
        // Only a real AI answer is worth caching: caching the fallback would mean
        // "the AI was busy" sticks for the next person asking the same question.
        if (CoachResult.SOURCE_AI.equals(out.source)) {
            cache.put(resumeText, targetText, out);
        }
        return out;
    }

    /** Hash input for the cache: resume + whatever the run is tuned to. */
    static String targetCacheText(Target target, ParsedJob jobParse) {
        if (target == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(target.kind() == null ? "" : target.kind());
        if (jobParse != null) {
            sb.append('\u0001').append(jobParse.title)
                    .append('\u0001').append(jobParse.requiredSkills)
                    .append('\u0001').append(jobParse.bonusSkills);
        } else if (target.jdText() != null) {
            sb.append('\u0001').append(target.jdText());
        }
        return sb.toString();
    }

    /** Visible for tests: prove a repeat did not reach the model. */
    public CoachCache cache() {
        return cache;
    }

    /** Visible for tests and diagnostics. */
    public boolean aiAvailable() {
        return coachAi != null && coachAi.isAvailable();
    }

    /** Applications this seeker can pick as a target, newest first. */
    public List<java.util.Map<String, Object>> targetApplications(Long seekerId) {
        List<java.util.Map<String, Object>> out = new ArrayList<>();
        for (ApplicationEntity a : appRepo.findBySeekerIdOrderByAppliedAtDesc(seekerId)) {
            JobPostingEntity job = jobRepo.findById(a.jobId).orElse(null);
            if (job == null) {
                continue;
            }
            java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("applicationId", a.id);
            m.put("title", job.title);
            m.put("company", null);
            m.put("status", a.status == null ? null : a.status.name());
            m.put("appliedAt", a.appliedAt);
            out.add(m);
        }
        return out;
    }

    /** The limits the page should draw with. Served so the page cannot disagree. */
    public java.util.Map<String, Object> limits(int runsPerHour) {
        java.util.Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("maxResumeChars", maxResumeChars);
        out.put("maxJdChars", jdCheckService.maxJdChars());
        out.put("minJdChars", JdCheckService.MIN_JD_CHARS);
        out.put("runsPerHour", runsPerHour);
        return out;
    }
}
