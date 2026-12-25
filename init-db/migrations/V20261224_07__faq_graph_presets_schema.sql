-- Items 4, 6, 7, 12, 13 additive schema (MySQL 8.0, idempotent)

SET @kb_type_col := (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'knowledge_base' AND COLUMN_NAME = 'kb_type'
);
SET @sql_kb_type := IF(@kb_type_col = 0,
  "ALTER TABLE `knowledge_base` ADD COLUMN `kb_type` VARCHAR(16) NOT NULL DEFAULT 'document' AFTER `description`",
  'SELECT 1');
PREPARE s1 FROM @sql_kb_type; EXECUTE s1; DEALLOCATE PREPARE s1;

SET @doc_hash_col := (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'document' AND COLUMN_NAME = 'content_hash'
);
SET @sql_doc_hash := IF(@doc_hash_col = 0,
  "ALTER TABLE `document` ADD COLUMN `content_hash` VARCHAR(64) NULL AFTER `file_id`, ADD INDEX `idx_doc_kb_hash` (`knowledge_base_id`, `content_hash`)",
  'SELECT 1');
PREPARE s2 FROM @sql_doc_hash; EXECUTE s2; DEALLOCATE PREPARE s2;

SET @doc_src_col := (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'document' AND COLUMN_NAME = 'source_url'
);
SET @sql_doc_src := IF(@doc_src_col = 0,
  "ALTER TABLE `document` ADD COLUMN `source_url` VARCHAR(1000) NULL AFTER `content_hash`",
  'SELECT 1');
PREPARE s3 FROM @sql_doc_src; EXECUTE s3; DEALLOCATE PREPARE s3;

CREATE TABLE IF NOT EXISTS `kb_faq_entry` (
  `id` VARCHAR(64) NOT NULL PRIMARY KEY,
  `knowledge_base_id` VARCHAR(64) NOT NULL,
  `standard_question` VARCHAR(500) NOT NULL,
  `similar_questions_json` TEXT NULL,
  `negative_questions_json` TEXT NULL,
  `answer` TEXT NOT NULL,
  `category` VARCHAR(64) NULL,
  `direct_hit_enabled` TINYINT(1) NOT NULL DEFAULT 1,
  `hit_count` INT NOT NULL DEFAULT 0,
  `status` TINYINT(1) NOT NULL DEFAULT 1,
  `created_by` BIGINT NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  INDEX `idx_faq_kb_status` (`knowledge_base_id`, `status`),
  INDEX `idx_faq_updated` (`updated_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `kb_entity` (
  `id` VARCHAR(64) NOT NULL PRIMARY KEY,
  `knowledge_base_id` VARCHAR(64) NOT NULL,
  `name` VARCHAR(128) NOT NULL,
  `entity_type` VARCHAR(32) NOT NULL DEFAULT 'CONCEPT',
  `description` VARCHAR(500) NULL,
  `source_doc_id` VARCHAR(64) NULL,
  `weight` INT NOT NULL DEFAULT 1,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY `uk_kb_entity_name` (`knowledge_base_id`, `name`),
  INDEX `idx_kb_entity_kb` (`knowledge_base_id`, `weight`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `kb_relation` (
  `id` VARCHAR(64) NOT NULL PRIMARY KEY,
  `knowledge_base_id` VARCHAR(64) NOT NULL,
  `source_entity` VARCHAR(128) NOT NULL,
  `relation_type` VARCHAR(64) NOT NULL,
  `target_entity` VARCHAR(128) NOT NULL,
  `evidence` VARCHAR(500) NULL,
  `source_doc_id` VARCHAR(64) NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  INDEX `idx_kb_rel_kb` (`knowledge_base_id`),
  INDEX `idx_kb_rel_src` (`knowledge_base_id`, `source_entity`),
  INDEX `idx_kb_rel_tgt` (`knowledge_base_id`, `target_entity`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `ai_agent_preset` (
  `id` VARCHAR(64) NOT NULL PRIMARY KEY,
  `name` VARCHAR(100) NOT NULL,
  `description` VARCHAR(300) NULL,
  `icon` VARCHAR(32) NOT NULL DEFAULT 'ChatDotRound',
  `system_prompt` TEXT NOT NULL,
  `default_kb_id` VARCHAR(64) NULL,
  `default_space_id` VARCHAR(64) NULL,
  `temperature` DECIMAL(3,2) NOT NULL DEFAULT 0.20,
  `web_search_enabled` TINYINT(1) NOT NULL DEFAULT 0,
  `is_builtin` TINYINT(1) NOT NULL DEFAULT 0,
  `created_by` BIGINT NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
