-- Module B: WeCom (Enterprise WeChat) integration tables
-- Supports directory sync, PC QR SSO, offboarding auto-disable, and bot sessions.

CREATE TABLE IF NOT EXISTS `wecom_config` (
  `id` INT NOT NULL PRIMARY KEY,
  `enabled` TINYINT(1) NOT NULL DEFAULT 0,
  `corp_id` VARCHAR(128) NULL,
  `agent_id` VARCHAR(64) NULL,
  `corp_secret` VARCHAR(255) NULL,
  `callback_token` VARCHAR(128) NULL,
  `encoding_aes_key` VARCHAR(128) NULL,
  `api_base_url` VARCHAR(255) NOT NULL DEFAULT 'https://qyapi.weixin.qq.com',
  `default_kb_id` VARCHAR(64) NOT NULL DEFAULT 'default',
  `oauth_redirect_uri` VARCHAR(500) NULL,
  `auto_create_user` TINYINT(1) NOT NULL DEFAULT 1,
  `sync_cron_enabled` TINYINT(1) NOT NULL DEFAULT 0,
  `updated_by` BIGINT NULL,
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `wecom_sync_log` (
  `id` BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
  `sync_type` VARCHAR(32) NOT NULL DEFAULT 'manual',
  `status` VARCHAR(20) NOT NULL DEFAULT 'success',
  `dept_count` INT NOT NULL DEFAULT 0,
  `user_count` INT NOT NULL DEFAULT 0,
  `created_users` INT NOT NULL DEFAULT 0,
  `disabled_users` INT NOT NULL DEFAULT 0,
  `message` VARCHAR(1000) NULL,
  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  INDEX `idx_wecom_sync_created` (`created_at`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS `wecom_bot_session` (
  `wecom_user_id` VARCHAR(128) NOT NULL,
  `chat_id` VARCHAR(128) NOT NULL DEFAULT 'direct',
  `conversation_id` VARCHAR(64) NULL,
  `knowledge_base_id` VARCHAR(64) NOT NULL DEFAULT 'default',
  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
  PRIMARY KEY (`wecom_user_id`, `chat_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
