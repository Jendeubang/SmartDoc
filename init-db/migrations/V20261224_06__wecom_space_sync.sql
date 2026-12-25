-- P0: Link WeCom departments and offboarding directly with InfoHub 4-table enterprise spaces

SET @col_exists := (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'kb_space' AND COLUMN_NAME = 'wecom_dept_id'
);
SET @sql := IF(@col_exists = 0,
  'ALTER TABLE `kb_space` ADD COLUMN `wecom_dept_id` BIGINT NULL AFTER `owner_user_id`, ADD UNIQUE KEY `uk_kb_space_wecom_dept` (`wecom_dept_id`)',
  'SELECT 1');
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

SET @cfg_col := (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'wecom_config' AND COLUMN_NAME = 'auto_sync_space'
);
SET @sql2 := IF(@cfg_col = 0,
  'ALTER TABLE `wecom_config` ADD COLUMN `auto_sync_space` TINYINT(1) NOT NULL DEFAULT 1 AFTER `auto_create_user`',
  'SELECT 1');
PREPARE stmt2 FROM @sql2;
EXECUTE stmt2;
DEALLOCATE PREPARE stmt2;

SET @wh_col := (
  SELECT COUNT(*) FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'wecom_config' AND COLUMN_NAME = 'group_webhook_url'
);
SET @sql3 := IF(@wh_col = 0,
  'ALTER TABLE `wecom_config` ADD COLUMN `group_webhook_url` VARCHAR(500) NULL AFTER `oauth_redirect_uri`',
  'SELECT 1');
PREPARE stmt3 FROM @sql3;
EXECUTE stmt3;
DEALLOCATE PREPARE stmt3;

-- Allow NULL phone for WeCom-synced accounts (WeCom privacy policy hides mobile for self-built apps)
ALTER TABLE `user` MODIFY COLUMN `phone` VARCHAR(20) COLLATE utf8mb4_unicode_ci NULL COMMENT '手机号（企微同步可为空）';
