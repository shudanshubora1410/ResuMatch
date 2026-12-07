-- ResuMatch Phase 2 — hybrid (rule + semantic) scoring
--
-- Adds three nullable columns to company_scores so the pure rule score stays
-- visible next to the semantic score and the final hybrid score.
--
-- They are nullable on purpose: rows written before Phase 2 have no semantic
-- data, and for those rows total_score still equals the rule score.
--
--   rule_score           pure rule-engine score (unchanged engine)
--   semantic_score       semantic sub-score 0-100, NULL when embeddings were unavailable
--   semantic_available   1 only when a semantic score contributed to total_score
--
-- Run this ONCE against an existing MySQL database that was created from the
-- old schema-mysql.sql. Fresh databases get the columns from schema-mysql.sql
-- and do not need this file.
--
--   mysql -h <host> -u <user> -p <database> < migrations/phase2-company-scores.sql
--
-- Safe to run more than once? ADD COLUMN is not idempotent in MySQL 8.0 before
-- 8.0.29. If you are unsure whether it already ran, check first:
--
--   SHOW COLUMNS FROM company_scores LIKE 'rule_score';

ALTER TABLE `company_scores`
  ADD COLUMN `rule_score` double DEFAULT NULL,
  ADD COLUMN `semantic_score` double DEFAULT NULL,
  ADD COLUMN `semantic_available` tinyint(1) DEFAULT NULL;

-- No backfill, by design. Rows written before Phase 2 keep rule_score = NULL
-- and their original total_score: they were scored by the rule engine alone and
-- rewriting them would invent history. Want a clean slate for a demo? Delete
-- the data/ directory (H2) and let the app re-seed.
