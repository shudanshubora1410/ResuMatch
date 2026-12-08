-- Phase 2e: score version + the display columns the seeker page reads.
--
-- Additive and nullable, by design: every row written before this migration
-- keeps scoring_version = NULL, which the UI reports as "Calculated on <date>
-- with an older version." Nothing here changes how a score is computed.
--
--   scoring_version              which formula version produced the row
--   base_score                   the rule-score contribution, kept separately
--   legacy_recommendations_json  the engine's original recommendation list
--   ai_skills_json               the AI-found skills with their evidence quotes
--   ai_note                      why the AI part is missing, when it is
--
-- Run ONCE against an existing MySQL database:
--
--   mysql -h <host> -u <user> -p <database> < migrations/phase2e-score-version.sql
--
-- Fresh databases get these columns from schema-mysql.sql. H2 (the default)
-- gets them from hibernate ddl-auto=update and needs no manual step.
--
-- Not idempotent in MySQL 8.0 before 8.0.29. Check first if unsure:
--   SHOW COLUMNS FROM company_scores LIKE 'scoring_version';

ALTER TABLE `company_scores`
  ADD COLUMN `scoring_version` int DEFAULT NULL,
  ADD COLUMN `base_score` double DEFAULT NULL,
  ADD COLUMN `legacy_recommendations_json` longtext COLLATE utf8mb4_unicode_ci,
  ADD COLUMN `ai_skills_json` longtext COLLATE utf8mb4_unicode_ci,
  ADD COLUMN `ai_note` varchar(300) COLLATE utf8mb4_unicode_ci DEFAULT NULL;

-- Old rows are NOT backfilled: their true version is unknown, and marking them
-- current would hide exactly the staleness this feature exists to surface.
-- Use the "Refresh my scores" button on the My Scores page instead - it
-- recomputes one application at a time under the current version.
