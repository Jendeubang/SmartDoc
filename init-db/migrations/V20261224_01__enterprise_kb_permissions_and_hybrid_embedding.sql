-- Module A: Enterprise departments, KB-level permissions (dept + user whitelist),
-- user enterprise/WeCom columns, and local embedding routing configuration.

CREATE TABLE IF NOT EXISTS `sys_department` (
  `id` VARCHAR(64) NOT NULL PRIMARY KEY,
  `name` VARCHAR(128) NOT NULL,
  `parent_id` VARCHAR(64) NULL,
  `wecom_dept_id` BIGINT NULL,
  `sort_order` INT NOT NULL DEFAULT 0,
  `status` TINYINT(1) NOT NULL DEFAULT 1,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  UNIQUE KEY `uk_dept_wecom` (`wecom_dept_id`),
  INDEX `idx_dept_parent` (`parent_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `kb_permission` (
  `id` VARCHAR(64) NOT NULL PRIMARY KEY,
  `knowledge_base_id` VARCHAR(64) NOT NULL,
  `subject_type` VARCHAR(16) NOT NULL COMMENT 'DEPT or USER',
  `subject_id` VARCHAR(64) NOT NULL,
  `role` VARCHAR(16) NOT NULL DEFAULT 'viewer' COMMENT 'viewer, editor, admin',
  `created_by` BIGINT NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  UNIQUE KEY `uk_kb_subject` (`knowledge_base_id`, `subject_type`, `subject_id`),
  INDEX `idx_kb_perm_subject` (`subject_type`, `subject_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

ALTER TABLE `user` ADD COLUMN IF NOT EXISTS `dept_id` VARCHAR(64) NULL COMMENT '所属部门ID';
ALTER TABLE `user` ADD COLUMN IF NOT EXISTS `wecom_user_id` VARCHAR(128) NULL COMMENT '企业微信成员UserID';
ALTER TABLE `user` ADD COLUMN IF NOT EXISTS `wecom_status` TINYINT(1) NULL COMMENT '企业微信成员状态';

ALTER TABLE `hybrid_routing_config`
  ADD COLUMN IF NOT EXISTS `local_embedding_model` VARCHAR(128) NOT NULL DEFAULT 'qwen2.5:3b';
ALTER TABLE `hybrid_routing_config`
  ADD COLUMN IF NOT EXISTS `local_embedding_base_url` VARCHAR(255) NOT NULL DEFAULT 'http://host.docker.internal:11434';
ALTER TABLE `hybrid_routing_config`
  ADD COLUMN IF NOT EXISTS `local_embedding_required` TINYINT(1) NOT NULL DEFAULT 0;
