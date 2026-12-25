-- P1: Open API data hub gateway tables (API Key RBAC + external_id idempotent document mapping)

CREATE TABLE IF NOT EXISTS `open_api_key` (
  `id` VARCHAR(64) NOT NULL PRIMARY KEY,
  `name` VARCHAR(128) NOT NULL,
  `key_prefix` VARCHAR(24) NOT NULL,
  `key_hash` VARCHAR(64) NOT NULL,
  `scopes` VARCHAR(255) NOT NULL DEFAULT 'retrieve,chat',
  `allowed_kb_ids` TEXT NOT NULL,
  `rate_limit_rpm` INT NOT NULL DEFAULT 60,
  `status` TINYINT(1) NOT NULL DEFAULT 1,
  `expires_at` DATETIME NULL,
  `last_used_at` DATETIME NULL,
  `created_by` BIGINT NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY `uk_open_api_key_hash` (`key_hash`),
  INDEX `idx_open_api_status` (`status`, `created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `open_api_external_doc` (
  `api_key_id` VARCHAR(64) NOT NULL,
  `external_id` VARCHAR(128) NOT NULL,
  `knowledge_base_id` VARCHAR(64) NOT NULL,
  `document_id` VARCHAR(64) NOT NULL,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`api_key_id`, `external_id`),
  INDEX `idx_open_ext_doc` (`document_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
