-- Module C: QA feedback & knowledge blindspot loop + WeCom alert log

CREATE TABLE IF NOT EXISTS `qa_feedback` (
  `id` VARCHAR(64) NOT NULL PRIMARY KEY,
  `trace_id` VARCHAR(64) NULL,
  `conversation_id` VARCHAR(64) NULL,
  `knowledge_base_id` VARCHAR(64) NOT NULL DEFAULT 'default',
  `user_id` BIGINT NULL,
  `channel` VARCHAR(20) NOT NULL DEFAULT 'web' COMMENT 'web or wecom',
  `rating` VARCHAR(16) NOT NULL COMMENT 'up or down',
  `category` VARCHAR(40) NULL COMMENT 'missing_info, outdated, inaccurate, wrong_citation, other',
  `question` LONGTEXT NULL,
  `original_answer` LONGTEXT NULL,
  `correction` LONGTEXT NULL,
  `status` VARCHAR(20) NOT NULL DEFAULT 'open' COMMENT 'open, resolved, promoted, ignored',
  `promoted_document_id` VARCHAR(64) NULL,
  `resolved_by` BIGINT NULL,
  `resolved_at` DATETIME NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  INDEX `idx_qa_fb_status` (`status`, `created_at`),
  INDEX `idx_qa_fb_kb` (`knowledge_base_id`, `rating`),
  INDEX `idx_qa_fb_trace` (`trace_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `wecom_alert_log` (
  `id` BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  `alert_type` VARCHAR(40) NOT NULL,
  `tier` VARCHAR(20) NOT NULL DEFAULT 'info',
  `target_id` VARCHAR(128) NULL,
  `recipients` VARCHAR(500) NULL,
  `title` VARCHAR(200) NOT NULL,
  `content` TEXT NULL,
  `delivered` TINYINT(1) NOT NULL DEFAULT 0,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  INDEX `idx_wecom_alert_created` (`created_at`),
  INDEX `idx_wecom_alert_type` (`alert_type`, `tier`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
