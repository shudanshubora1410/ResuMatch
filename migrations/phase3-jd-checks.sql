-- Phase 3: table for "Check a job" history on an existing MySQL install.
--
-- Safe to run more than once. Holds no JD text and no resume text - only the
-- title/company the seeker typed, a SHA-256 of the pasted text, the score, its
-- label and when it happened.

CREATE TABLE IF NOT EXISTS `jd_checks` (
  `id` bigint NOT NULL AUTO_INCREMENT,
  `seeker_id` bigint NOT NULL,
  `title` varchar(200) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `company` varchar(200) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `jd_hash` varchar(64) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `final_score` double DEFAULT NULL,
  `label` varchar(40) COLLATE utf8mb4_unicode_ci DEFAULT NULL,
  `created_at` datetime(6) NOT NULL,
  PRIMARY KEY (`id`),
  KEY `idx_jd_checks_seeker` (`seeker_id`,`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
