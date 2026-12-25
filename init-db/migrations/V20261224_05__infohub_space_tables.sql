-- InfoHub-aligned 4-table enterprise space schema (ported from 000012_organizations.up.sql to MySQL 8.0)
-- First creator becomes enterprise ADMIN & primary space owner; subsequent users register via invite link.

CREATE TABLE IF NOT EXISTS `kb_space` (
  `id` VARCHAR(64) NOT NULL PRIMARY KEY,
  `name` VARCHAR(128) NOT NULL,
  `description` VARCHAR(500) NULL,
  `owner_user_id` BIGINT NULL,
  `invite_code` VARCHAR(32) NULL,
  `invite_code_expires_at` DATETIME NULL,
  `invite_code_validity_days` SMALLINT NOT NULL DEFAULT 7 COMMENT '0=永不过期, 1/7/30天',
  `default_member_role` VARCHAR(20) NOT NULL DEFAULT 'viewer' COMMENT 'viewer or editor',
  `require_approval` TINYINT(1) NOT NULL DEFAULT 0,
  `member_limit` INT NOT NULL DEFAULT 0 COMMENT '0表示不限人数',
  `is_primary` TINYINT(1) NOT NULL DEFAULT 0,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `deleted_at` DATETIME NULL,
  UNIQUE KEY `uk_kb_space_invite` (`invite_code`),
  INDEX `idx_kb_space_owner` (`owner_user_id`),
  INDEX `idx_kb_space_deleted` (`deleted_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `kb_space_member` (
  `id` VARCHAR(64) NOT NULL PRIMARY KEY,
  `space_id` VARCHAR(64) NOT NULL,
  `user_id` BIGINT NOT NULL,
  `role` VARCHAR(20) NOT NULL DEFAULT 'viewer' COMMENT 'admin, editor, viewer',
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY `uk_space_member` (`space_id`, `user_id`),
  INDEX `idx_space_member_user` (`user_id`),
  INDEX `idx_space_member_role` (`role`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `kb_space_share` (
  `id` VARCHAR(64) NOT NULL PRIMARY KEY,
  `knowledge_base_id` VARCHAR(64) NOT NULL,
  `space_id` VARCHAR(64) NOT NULL,
  `shared_by_user_id` BIGINT NULL,
  `permission` VARCHAR(20) NOT NULL DEFAULT 'viewer' COMMENT 'admin, editor, viewer',
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  `deleted_at` DATETIME NULL,
  UNIQUE KEY `uk_kb_space_share` (`knowledge_base_id`, `space_id`),
  INDEX `idx_kb_share_space` (`space_id`, `deleted_at`),
  INDEX `idx_kb_share_kb` (`knowledge_base_id`, `deleted_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `kb_space_join_request` (
  `id` VARCHAR(64) NOT NULL PRIMARY KEY,
  `space_id` VARCHAR(64) NOT NULL,
  `user_id` BIGINT NOT NULL,
  `status` VARCHAR(20) NOT NULL DEFAULT 'pending' COMMENT 'pending, approved, rejected',
  `requested_role` VARCHAR(20) NOT NULL DEFAULT 'viewer',
  `message` VARCHAR(500) NULL,
  `reviewed_by` BIGINT NULL,
  `reviewed_at` DATETIME NULL,
  `review_message` VARCHAR(500) NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  INDEX `idx_space_join_space_status` (`space_id`, `status`),
  INDEX `idx_space_join_user` (`user_id`, `status`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Unify user table collation with utf8mb4_unicode_ci used by knowledge_base/kb_permission/kb_space*
ALTER TABLE `user` CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
