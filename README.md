# ResuMatch

A zero-cost, full-stack recruitment platform that helps job seekers improve resume quality and helps recruiters shortlist candidates using a transparent, rule-based ATS scoring engine.

> Java 17 + Spring Boot 3.2.5 + H2 / MySQL 8 + Apache PDFBox. No paid services, no AI/ML libraries in the scoring engine.

![Dashboard preview](preview-dashboard.png)

## Highlights

- **Transparent scoring** — the same formula and breakdown is shown to both candidate and recruiter
- **Two cooperating services** — `GeneralScoreService` for resume-only scoring, `CompanyScoreService` for (resume, job) matching
- **Three-sided workflow** — Seeker, Recruiter, Admin
- **Resume parsing** — PDF, DOCX, and TXT
- **One-click demo seeder** — populates 3 seekers, 3 recruiters, 6 jobs, 15 applications, 1 pending moderation report
- **Live scoring widget** on the public landing page — paste skills, get a projected score, no signup required
- **Optional Gemini integration** with a deterministic template fallback — works fully without any API key

---

## Features

### For job seekers

- Register with name, email, phone, password
- Upload resume (PDF, DOCX, TXT — max 10 MB)
- Get a **general ATS score (0–100)** with 5 sub-scores: formatting, completeness, structure, skills, experience
- See an **explainable score breakdown** — every point traceable to a rule
- Browse and filter open jobs, apply with one click
- See a **company-specific score** for every applied job (matched / missing skills + ranked recommendations)
- **What-if simulator** — add a hypothetical skill and see your projected score instantly
- **Skills gap insight** — see which must-have skills you consistently miss across applications
- Track application status with a full audit trail
- **Download PDF ATS report**
- **Version comparison** — see what changed between two resume versions and the score delta

### For recruiters

- Register with company + recruiter details
- Post jobs with **must-have / nice-to-have** skills and numeric weights
- See applicants ranked by score (descending) with full match/miss breakdown
- Update application status (Applied / Under Review / Shortlisted / Rejected) with an audit trail
- **Bulk action by score band** — e.g. shortlist everyone scoring 80+
- Per-job analytics: total applicants, shortlist rate, average score, top missing skills
- Close / open jobs anytime

### For admins

- Platform metrics: users, jobs, applications, pending reports
- Disable / enable user accounts
- Close / open any job
- **Moderation queue** — review seeker reports on jobs (dismiss, close job, disable recruiter)
- **One-click demo data seeder** for viva and demonstration

### Cross-cutting

- **Synonym/alias-aware** skill matching — `js → javascript`, `reactjs → react`, `node js → node.js`, `mysql server → mysql`, `c++ → cpp`
- **Rule-based, fully explainable** scoring (no AI/ML libraries in the engine)
- Session-based auth with **rate limiting** on failed logins
- Password reset via email token (logged to console in dev mode)
- Optional 2FA scaffold (email OTP — table ready, UI toggle settable per user)
- Seeded skills dictionary (50+ canonical skills, 200+ aliases) and an admin user

---

## Architecture

```
Browser
  │  HTML / CSS / vanilla JS + Chart.js (no SPA framework)
  │
  ▼
Spring Boot 3.2 (Java 17)
  │
  ├── Controllers  ──►  Services  ──►  Repositories
  │     auth, resume, jobs, applications, admin, dashboards
  │
  ├── ATS Engine (pure rule-based, no ML)
  │     TextNormalizer · SectionDetector · AliasIndex
  │     GeneralScoreService · CompanyScoreService
  │     FormattingChecker · AtsWeights
  │
  ├── Notifications (async, log + persist)
  ├── PDF reports (Apache PDFBox)
  └── AI description (Gemini, with template fallback)
  │
  ▼ JPA
Database
  ├── MySQL 8 (production)
  └── H2 file mode (dev fallback, ./data/resumatch.mv.db)
```

**Packages:** `auth`, `user`, `resume`, `parsing`, `skills`, `ats`, `jobs`, `applications`, `dashboards`, `admin`, `notifications`, `reports`, `ai`, `common`, `config`. 92 Java files, modular monolith, single deployable JAR.

---

## Scoring formulas

The general ATS score is pure rule-based. The company-specific score is a **hybrid**: the unchanged rule engine blended with a semantic (embedding) component when an embedding provider is configured. Rule weights live in one file (`ats/AtsWeights.java`); semantic weights live in `semantic/SemanticProperties.java` (`resumatch.semantic.*`).

### General ATS (out of 100)

| Component     | Max | Signal |
|---------------|----:|--------|
| Formatting    |  20 | Severity-weighted deductions from `FormattingChecker` flags |
| Completeness  |  15 | Email + phone + name + summary presence |
| Structure     |  20 | Up to 6 standard sections detected |
| Skills        |  25 | Distinct canonical skills found (penalised if no Skills section) |
| Experience    |  20 | Years (date-range heuristic) + projects presence |

### Company-specific (out of 100)

| Component      | Max | Signal |
|----------------|----:|--------|
| Must-have      |  50 | `sum(matched weights) / sum(all weights) × 50` |
| Nice-to-have   |  20 | `sum(matched weights) / sum(all weights) × 20` |
| Experience     |  15 | Estimated years (capped at 5y) |
| Education      |   5 | Degree keyword + section presence |
| Formatting     |  10 | Deductions for high / medium severity flags |

Every score persists a JSON explanation with matched and missing skills, weights, and top recommendations — the same payload is shown on the seeker's detail panel and the recruiter's applicant dossier.

### Hybrid score (rule + semantic)

The company-specific number above is `ruleScore`. When embeddings are available, ResuMatch also computes `semanticScore` and blends the two:

```
totalScore = (1 - W) * ruleScore + W * semanticScore      W = 0.30, clamped 0-100, 1 decimal
semanticScore = DOC_WEIGHT * docSimilarity + COVERAGE_WEIGHT * skillCoverage

docSimilarity  = clamp((cos(resume, job) - FLOOR) / (CEIL - FLOOR)) * 100
skillCoverage  = sum(weight * credit) / sum(weight) * 100    over ALL must + nice skills
                 credit = 1.0 exact match | SEMANTIC_CREDIT semantically supported | 0
```

| Knob            | Env var                   | Default | Meaning |
|-----------------|---------------------------|--------:|---------|
| `W`             | `SEMANTIC_HYBRID_WEIGHT`  |  `0.30` | Weight of the semantic score in the final number |
| `FLOOR`         | `SEMANTIC_FLOOR`          |  `0.70` | Cosine mapped to 0 (PROVISIONAL) |
| `CEIL`          | `SEMANTIC_CEIL`           |  `0.86` | Cosine mapped to 100 (PROVISIONAL) |
| `SKILL_THRESHOLD`| `SEMANTIC_SKILL_THRESHOLD`| `0.78` | Best-chunk cosine a missing skill must beat (PROVISIONAL) |
| `SKILL_MARGIN`  | `SEMANTIC_SKILL_MARGIN`   |  `0.05` | ...and how far it must beat the *mean* chunk cosine (PROVISIONAL) |
| query form      | `SEMANTIC_SKILL_QUERY_TEMPLATE` | `{skill}` | Text embedded per skill; alternatives below |
| `SEMANTIC_CREDIT`| `SEMANTIC_CREDIT`        |  `0.60` | Coverage credit for a semantically supported skill |
| `DOC_WEIGHT`    | `SEMANTIC_DOC_WEIGHT`     |  `0.40` | Doc-similarity share of the semantic score |
| `COVERAGE_WEIGHT`| `SEMANTIC_COVERAGE_WEIGHT`| `0.60` | Skill-coverage share of the semantic score |

How it works, in one paragraph: contact details, URLs and the name line are stripped, then the resume is chunked into 200–450-character groups of whole bullets/lines (max 30 chunks), preferring the summary / experience / projects / skills sections; every chunk is embedded and averaged into one resume vector, the job text (title + description + skill names, capped at 6,000 chars) is embedded separately, and cosine between the two is calibrated into `docSimilarity`. For every skill that did **not** match exactly, the best chunk cosine must clear `SKILL_THRESHOLD` **and** beat the mean chunk cosine by `SKILL_MARGIN` — only then is the skill *semantically supported*, earning partial coverage credit, with the matching chunk kept as a ≤140-character snippet at a word boundary ("Your resume suggests experience with X… add the exact keyword"). The margin is what stops a phrase that merely sounds resume-shaped from being "found" in every chunk; with a single-chunk resume it cannot discriminate, so the threshold is raised by the same 0.05 instead. All embeddings go through a per-text SHA-256 cache, so re-scoring the same resume or running the what-if simulator costs **zero** extra API calls: one new application = one batched embedding request. The cache is a **bounded LRU** (`AI_EMBED_CACHE_ENTRIES`, default 2000 ≈ 12 MB): past the cap the least-recently-used vector is dropped, so memory stays flat on a small host even as new resumes arrive. Embeddings use a shorter timeout than chat (`AI_EMBEDDING_TIMEOUT_SECONDS`, default 15 s vs 60 s) because a stalled embedding call sits in the apply path, while job-description generation does not.

**Fallback contract.** If embeddings are unavailable for any reason — no key, `AI_EMBEDDING_PROVIDER=none`, quota error, timeout, malformed response — `semanticAvailable` is `false`, the semantic fields are `null`, and `totalScore` is *exactly* the rule score. No retries: a single WARN line names the provider and status. `SEMANTIC_ENABLED=false` gives the same rule-only behaviour without even attempting a call.

**These defaults are PROVISIONAL.** `FLOOR`/`CEIL` come from a handful of real `gemini-embedding-001` measurements (an unrelated resume/job pair scored ~0.71, a strong Java pair ~0.835) and `SKILL_THRESHOLD`/`SKILL_MARGIN` from the observed 0.69–0.74 band of unrelated skills. They are conservative, not calibrated. To calibrate properly, run the endpoint:

```bash
SEMANTIC_CALIBRATION=true GEMINI_API_KEY=... java -jar target/resumatch.jar
# log in as an admin in the same browser session, then:
curl -b cookies.txt http://localhost:8080/api/admin/semantic/calibration | jq . > calib.json
```

It returns every seeker's latest resume against every OPEN job (capped at 60 pairs) with `docSimilarityRaw` and, per job skill, `bestChunkCosine` / `meanChunkCosine` / `bestChunkSnippet` for all three query forms — plus 20 labelled cases (10 paraphrases the demo resumes imply, 10 unrelated) and a summary block naming, per query form, the threshold that separates them best and how many cases it gets right. Set `FLOOR` just above the highest unrelated `docSimilarityRaw`, `CEIL` at/just below the lowest strong-match value, and `SKILL_THRESHOLD` between the two skill clusters. Details in `PHASE2-NOTES.md`.

**Privacy.** Semantic scoring sends resume text and job text to the configured AI provider (Google Gemini by default). Nothing is stored at the provider beyond the request; vectors are not persisted — only the derived scores and short snippets are. Set `AI_EMBEDDING_PROVIDER=none` or `SEMANTIC_ENABLED=false` to keep resume text entirely local; scoring then falls back to the rule engine. The calibration endpoint is **off by default** (`SEMANTIC_CALIBRATION=false`) and is ADMIN-only when on: it embeds every resume it can see, so it should never be reachable in normal operation.

---

## Run it locally

### Prerequisites

- Java 17 or 21
- Maven 3.9+
- (Optional) MySQL 8

### Quick start — H2 file-backed, zero setup

**Windows (easiest):** just double-click `run.bat`. It auto-detects your MySQL and uses it if configured, otherwise falls back to H2.

**Mac / Linux:** `./run.sh`

**Manual:**
```bash
cd resumatch
mvn -DskipTests package
java -jar target/resumatch.jar
# open http://localhost:8080
```

The default profile (`h2`) uses an H2 file in `./data/resumatch.mv.db` so data persists between restarts. To wipe data, delete the `data/` and `storage/` folders.

### With MySQL

Edit `run.bat` (Windows) or `run.sh` (Mac/Linux) and set the `DB_*` values, then run the script. The app will auto-detect and use MySQL.

Or run manually:
```bash
SPRING_PROFILES_ACTIVE=mysql \
  DB_HOST=localhost DB_PORT=3306 \
  DB_NAME=resumatch DB_USER=root DB_PASS=yourpassword \
  java -jar target/resumatch.jar
```

Schema is auto-created by Hibernate on first run (`ddl-auto=update`).

### Run tests

```bash
mvn test
```

### Demo flow

1. Open `http://localhost:8080`
2. **Job seeker** — click "I'm a job seeker", register, upload a PDF or DOCX resume, see your score, matched skills, formatting flags, and recommendations
3. **Recruiter** — in a private window, click "I'm a recruiter", register, post a job with weighted skills
4. As the seeker, browse jobs, apply, see your **company-specific score** in real time
5. Back as the recruiter, open the job's "Applicants" page to see the **ranked applicant list** with full breakdowns and status controls
6. **Admin** — log in at `/pages/admin-login.html` with `admin@resumatch.local` / `Admin@123`, then click **"Seed demo data"** to populate the platform with one click

### Demo accounts (after seeding)

| Role       | Email                     | Password       |
|------------|---------------------------|----------------|
| Admin      | `admin@resumatch.local`   | `Admin@123`    |
| Seeker 1   | `priya@demo.com`          | `Demo123pass`  |
| Seeker 2   | `rohan@demo.com`          | `Demo123pass`  |
| Seeker 3   | `aisha@demo.com`          | `Demo123pass`  |
| Recruiter  | `riya@technova.com`       | `Demo123pass`  |
| Recruiter  | `arjun@datapath.com`      | `Demo123pass`  |
| Recruiter  | `meera@orbitstudios.com`  | `Demo123pass`  |

---

## Deploy it

The app ships as a single self-contained JAR, so it runs anywhere with Java 17.

### Docker (Render / Railway / Koyeb / any VPS)

The included `Dockerfile` builds the JAR and ships it on a slim JRE image.

```bash
docker build -t resumatch .
docker run -p 8080:8080 -e RESUMATCH_AUTO_SEED=true resumatch
# open http://localhost:8080
```

On **Render**, set the runtime to `Docker` and the health check path to `/api/health`.

> `/api/health` deliberately touches **no database**, so it answers in ~3ms. An earlier
> version pointed the healthcheck at `/api/public/needs-seed`, which queries JPA
> repositories — under lazy initialization the first call rebuilt the entire
> Hibernate `EntityManagerFactory` *inside* the healthcheck request, timed out,
> and Render reported 502 Bad Gateway. Don't point a healthcheck at a DB-backed route.

### Plain JAR (no Docker, no account needed)

```bash
mvn -DskipTests package
java -jar target/resumatch.jar
```

### Cloud notes

- `SPRING_PROFILES_ACTIVE=h2` + `RESUMATCH_AUTO_SEED=true` is the zero-config combo.
  The auto-seeder repopulates demo data on every boot, which matters because
  free-tier containers have an **ephemeral filesystem** — the H2 file is wiped on
  every redeploy and every spin-down.
- For real persistence, point `DB_HOST` / `DB_USER` / `DB_PASS` at a managed
  MySQL and set `SPRING_PROFILES_ACTIVE=mysql`.

Full deployment guide and troubleshooting: **[DEPLOYMENT.md](DEPLOYMENT.md)**.

---

## API surface (selected)

All endpoints live under `/api` and return a uniform JSON envelope: `{ success, message, data, errors }`.

| Method | Path                                              | Auth      | Purpose                                       |
|--------|---------------------------------------------------|-----------|-----------------------------------------------|
| POST   | `/api/auth/register/seeker`                       | —         | Create seeker, lands on dashboard             |
| POST   | `/api/auth/register/recruiter`                    | —         | Create recruiter + company                    |
| POST   | `/api/auth/login`                                 | —         | Login by email or display name                |
| POST   | `/api/auth/forgot-password`                       | —         | Email reset token (logged in dev)             |
| POST   | `/api/auth/reset-password`                        | —         | Apply new password with token                 |
| POST   | `/api/auth/2fa/send-otp`                          | session   | Trigger email OTP (when 2FA enabled)          |
| POST   | `/api/seeker/resumes/upload`                      | SEEKER    | Multipart resume, returns parse + score       |
| GET    | `/api/seeker/resumes`                             | SEEKER    | List versions + scores                        |
| GET    | `/api/seeker/resumes/{id}/general-score`          | SEEKER    | One score with explanation                    |
| GET    | `/api/seeker/resumes/history`                     | SEEKER    | Trend series for Chart.js                     |
| GET    | `/api/seeker/jobs?location=&skill=&title=`        | SEEKER    | Browse open jobs with filters                 |
| POST   | `/api/seeker/jobs/{id}/apply`                     | SEEKER    | Apply, triggers company score                 |
| GET    | `/api/seeker/applications`                        | SEEKER    | My applications with status + score           |
| GET    | `/api/seeker/company-scores`                      | SEEKER    | All company scores, ranked                    |
| POST   | `/api/seeker/simulate-score`                      | SEEKER    | What-if with hypothetical skills              |
| GET    | `/api/seeker/skills-gap`                          | SEEKER    | Top missing must-have skills                  |
| GET    | `/api/seeker/reports/{versionId}/pdf`             | SEEKER    | Download ATS PDF report                       |
| POST   | `/api/recruiter/jobs`                             | RECRUITER | Create job with weighted skills               |
| PATCH  | `/api/recruiter/jobs/{id}/status`                 | RECRUITER | OPEN / CLOSED / FILLED                        |
| GET    | `/api/recruiter/jobs/{id}/applicants`             | RECRUITER | Ranked by score desc                          |
| PATCH  | `/api/recruiter/applications/{id}/status`         | RECRUITER | Update + audit                                |
| GET    | `/api/recruiter/applications/{id}/history`        | RECRUITER | Status timeline                               |
| GET    | `/api/recruiter/jobs/{id}/analytics`              | RECRUITER | Top missing skills + averages                 |
| POST   | `/api/recruiter/jobs/{id}/bulk-status`            | RECRUITER | Bulk update by score band                     |
| GET    | `/api/admin/dashboard`                            | ADMIN     | Platform metrics                              |
| PATCH  | `/api/admin/users/{id}/status`                    | ADMIN     | Disable / enable                              |
| PATCH  | `/api/admin/jobs/{id}/status`                     | ADMIN     | Override job status                           |
| POST   | `/api/admin/seed-demo-data`                       | ADMIN     | One-click demo seeder                         |
| POST   | `/api/admin/reset-demo-data`                      | ADMIN     | Wipe all data (admin preserved)               |
| POST   | `/api/public/score-demo`                          | —         | Public landing-page live scoring widget       |
| GET    | `/api/public/needs-seed`                          | —         | First-run banner check                        |
| GET    | `/api/health`                                     | —         | Liveness check — no DB access, ~3ms response  |
| GET    | `/api/health/live`                                | —         | Alias of `/api/health`                       |

---

## Configuration

All configuration is externalised via environment variables. **No secrets in source code.**

| Variable                    | Default                  | Purpose                                    |
|-----------------------------|--------------------------|--------------------------------------------|
| `PORT`                      | `8080`                   | HTTP port                                  |
| `DB_HOST`                   | `localhost`              | MySQL host (mysql profile)                 |
| `DB_PORT`                   | `3306`                   | MySQL port                                 |
| `DB_NAME`                   | `resumatch`              | MySQL database name                        |
| `DB_USER`                   | `root`                   | MySQL user                                 |
| `DB_PASS`                   | `root`                   | MySQL password                             |
| `SPRING_PROFILES_ACTIVE`    | `h2`                     | Set to `mysql` to switch database          |
| `RESUMATCH_STORAGE`         | `${user.dir}/storage`    | Where uploaded files are kept              |
| `GEMINI_API_KEY`            | (unset)                  | Enables AI description and embeddings; falls back if unset |
| `GROQ_API_KEY`              | (unset)                  | Chat-only fallback provider (no embeddings)|
| `AI_CHAT_PROVIDER`          | `gemini`                 | `gemini` \| `groq` \| `none`               |
| `AI_EMBEDDING_PROVIDER`     | `gemini`                 | `gemini` \| `none` — `none` disables semantic scoring |
| `GEMINI_EMBED_MODEL`        | `gemini-embedding-001`   | Embedding model                            |
| `GEMINI_EMBED_DIMENSIONS`   | `768`                    | `outputDimensionality` sent with every embedding request |
| `AI_TIMEOUT_SECONDS`        | `60`                     | Chat request timeout                       |
| `AI_EMBEDDING_TIMEOUT_SECONDS` | `15`                  | Embedding request timeout (short on purpose: a hung embed must not stall an apply) |
| `AI_EMBED_CACHE_ENTRIES`    | `2000`                   | Bounded LRU cache of embedding vectors (~12 MB at 768 dims) |
| `SEMANTIC_ENABLED`          | `true`                   | Master switch for hybrid scoring           |
| `SEMANTIC_HYBRID_WEIGHT`    | `0.30`                   | Semantic share of the final score          |
| `SEMANTIC_FLOOR`            | `0.70`                   | Cosine -> 0 (PROVISIONAL)                  |
| `SEMANTIC_CEIL`             | `0.86`                   | Cosine -> 100 (PROVISIONAL)                |
| `SEMANTIC_SKILL_THRESHOLD`  | `0.78`                   | Skill-rescue cosine threshold (PROVISIONAL)|
| `SEMANTIC_SKILL_MARGIN`     | `0.05`                   | Required lead over the mean chunk cosine   |
| `SEMANTIC_SKILL_QUERY_TEMPLATE` | `{skill}`            | Text embedded per skill                    |
| `SEMANTIC_CALIBRATION`      | `false`                  | Exposes the ADMIN calibration endpoint      |
| `SEMANTIC_CREDIT`           | `0.60`                   | Coverage credit for a rescued skill        |
| `SEMANTIC_DOC_WEIGHT`       | `0.40`                   | Doc-similarity share                       |
| `SEMANTIC_COVERAGE_WEIGHT`  | `0.60`                   | Skill-coverage share                       |
| `RESUMATCH_AUTO_SEED`       | `false`                  | Seed demo data on boot (cloud deploys)     |

---

## Project layout

```
resumatch/
├── pom.xml
├── README.md
├── preview-dashboard.png
└── src/
    ├── main/
    │   ├── java/com/resumatch/
    │   │   ├── ResuMatchApplication.java
    │   │   ├── auth/          PasswordService, AuthService, AuthController
    │   │   ├── user/          entities + repos
    │   │   ├── skills/        Skill, SkillAlias, AliasIndexService, SkillSeed
    │   │   ├── parsing/       ResumeParser (PDFBox + POI)
    │   │   ├── resume/        ResumeService + Controller + entities
    │   │   ├── ats/           TextNormalizer, SectionDetector, AliasIndex,
    │   │   │                  FormattingChecker, AtsWeights,
    │   │   │                  GeneralScoreService, CompanyScoreService
    │   │   ├── jobs/          JobService + JobController + PublicJobController
    │   │   ├── applications/  ApplicationService + Controller + status history
    │   │   ├── dashboards/    Seeker & recruiter summary APIs
    │   │   ├── admin/         AdminController, AdminSeedController, ModerationController
    │   │   ├── notifications/ EmailService (async, log + persist)
    │   │   ├── reports/       ReportService (PDFBox) + ReportController
    │   │   ├── ai/            GeminiService + AiController
    │   │   ├── common/        Role, Status, ApiResponse, GlobalExceptionHandler, AdminSeed
    │   │   └── config/        WebMvc + static-storage config
    │   └── resources/
    │       ├── application.properties         (H2 default)
    │       ├── application-mysql.properties
    │       └── static/
    │           ├── index.html
    │           ├── css/app.css
    │           ├── js/app.js
    │           └── pages/   auth + dashboards for all roles
    └── test/java/com/resumatch/ats/
        ├── TextNormalizerTest.java
        └── CompanyScoreServiceTest.java
```

---

## Tests

`mvn test` runs the JUnit suite (10 tests, ~1s).

Notable coverage:
- Alias matching against the canonical skill dictionary
- Substring regression test — `JavaScript` must not be matched as `Java` (regression for a real bug)
- Normaliser edge cases (C++, C#, multi-word skills, hyphens, slashes)
- Company score service: must-have vs nice-to-have weighting, experience cap, formatting cap

---

## License

This project is for academic submission. All rights reserved by the authors.

## Authors

Final-year project, Department of Information Technology, G.L. Bajaj Institute of Technology and Management.

- **Shudanshu Sanjay Bora** (Group Leader)
- Ketan Saini
- Shivang Singh
- Sajal Rathore

Guided by **Ms. Pooja Tomar**, Assistant Professor, Department of IT.
