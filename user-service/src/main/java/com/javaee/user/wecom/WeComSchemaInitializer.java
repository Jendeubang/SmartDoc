package com.javaee.user.wecom;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Ensures WeCom config, sync log, and department tables exist on user-service startup.
 */
@Component
public class WeComSchemaInitializer implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(WeComSchemaInitializer.class);
    private final JdbcTemplate jdbc;

    public WeComSchemaInitializer(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS sys_department (
                      id VARCHAR(64) NOT NULL PRIMARY KEY,
                      name VARCHAR(128) NOT NULL,
                      parent_id VARCHAR(64) NULL,
                      wecom_dept_id BIGINT NULL,
                      sort_order INT NOT NULL DEFAULT 0,
                      status TINYINT(1) NOT NULL DEFAULT 1,
                      created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                      UNIQUE KEY uk_dept_wecom (wecom_dept_id),
                      INDEX idx_dept_parent (parent_id)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS wecom_config (
                      id INT NOT NULL PRIMARY KEY,
                      enabled TINYINT(1) NOT NULL DEFAULT 0,
                      corp_id VARCHAR(128) NULL,
                      agent_id VARCHAR(64) NULL,
                      corp_secret VARCHAR(255) NULL,
                      callback_token VARCHAR(128) NULL,
                      encoding_aes_key VARCHAR(128) NULL,
                      api_base_url VARCHAR(255) NOT NULL DEFAULT 'https://qyapi.weixin.qq.com',
                      default_kb_id VARCHAR(64) NOT NULL DEFAULT 'default',
                      oauth_redirect_uri VARCHAR(500) NULL,
                      auto_create_user TINYINT(1) NOT NULL DEFAULT 1,
                      sync_cron_enabled TINYINT(1) NOT NULL DEFAULT 0,
                      updated_by BIGINT NULL,
                      updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS wecom_sync_log (
                      id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                      sync_type VARCHAR(32) NOT NULL DEFAULT 'manual',
                      status VARCHAR(20) NOT NULL DEFAULT 'success',
                      dept_count INT NOT NULL DEFAULT 0,
                      user_count INT NOT NULL DEFAULT 0,
                      created_users INT NOT NULL DEFAULT 0,
                      disabled_users INT NOT NULL DEFAULT 0,
                      message VARCHAR(1000) NULL,
                      created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      INDEX idx_wecom_sync_created (created_at)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
            jdbc.update("""
                    INSERT IGNORE INTO wecom_config (id, enabled, api_base_url, default_kb_id, auto_create_user, sync_cron_enabled)
                    VALUES (1, 0, 'https://qyapi.weixin.qq.com', 'default', 1, 0)
                    """);
            ensureInfoHubSpaceTables();
            log.info("企业微信配置、通讯录同步与企业空间(4表)数据表已就绪");
        } catch (Exception e) {
            log.warn("初始化企业微信/空间数据表跳过: {}", e.getMessage());
        }
    }

    private void ensureInfoHubSpaceTables() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS kb_space (
                  id VARCHAR(64) NOT NULL PRIMARY KEY,
                  name VARCHAR(128) NOT NULL,
                  description VARCHAR(500) NULL,
                  owner_user_id BIGINT NULL,
                  wecom_dept_id BIGINT NULL,
                  invite_code VARCHAR(32) NULL,
                  invite_code_expires_at DATETIME NULL,
                  invite_code_validity_days SMALLINT NOT NULL DEFAULT 7,
                  default_member_role VARCHAR(20) NOT NULL DEFAULT 'viewer',
                  require_approval TINYINT(1) NOT NULL DEFAULT 0,
                  member_limit INT NOT NULL DEFAULT 0,
                  is_primary TINYINT(1) NOT NULL DEFAULT 0,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                  deleted_at DATETIME NULL,
                  UNIQUE KEY uk_kb_space_invite (invite_code),
                  UNIQUE KEY uk_kb_space_wecom_dept (wecom_dept_id),
                  INDEX idx_kb_space_owner (owner_user_id),
                  INDEX idx_kb_space_deleted (deleted_at)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS kb_space_member (
                  id VARCHAR(64) NOT NULL PRIMARY KEY,
                  space_id VARCHAR(64) NOT NULL,
                  user_id BIGINT NOT NULL,
                  role VARCHAR(20) NOT NULL DEFAULT 'viewer',
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                  UNIQUE KEY uk_space_member (space_id, user_id),
                  INDEX idx_space_member_user (user_id),
                  INDEX idx_space_member_role (role)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS kb_space_share (
                  id VARCHAR(64) NOT NULL PRIMARY KEY,
                  knowledge_base_id VARCHAR(64) NOT NULL,
                  space_id VARCHAR(64) NOT NULL,
                  shared_by_user_id BIGINT NULL,
                  permission VARCHAR(20) NOT NULL DEFAULT 'viewer',
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                  deleted_at DATETIME NULL,
                  UNIQUE KEY uk_kb_space_share (knowledge_base_id, space_id),
                  INDEX idx_kb_share_space (space_id, deleted_at),
                  INDEX idx_kb_share_kb (knowledge_base_id, deleted_at)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS kb_space_join_request (
                  id VARCHAR(64) NOT NULL PRIMARY KEY,
                  space_id VARCHAR(64) NOT NULL,
                  user_id BIGINT NOT NULL,
                  status VARCHAR(20) NOT NULL DEFAULT 'pending',
                  requested_role VARCHAR(20) NOT NULL DEFAULT 'viewer',
                  message VARCHAR(500) NULL,
                  reviewed_by BIGINT NULL,
                  reviewed_at DATETIME NULL,
                  review_message VARCHAR(500) NULL,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                  INDEX idx_space_join_space_status (space_id, status),
                  INDEX idx_space_join_user (user_id, status)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                """);
        ensureColumn("kb_space", "wecom_dept_id",
                "ALTER TABLE kb_space ADD COLUMN wecom_dept_id BIGINT NULL AFTER owner_user_id, ADD UNIQUE KEY uk_kb_space_wecom_dept (wecom_dept_id)");
        ensureColumn("wecom_config", "auto_sync_space",
                "ALTER TABLE wecom_config ADD COLUMN auto_sync_space TINYINT(1) NOT NULL DEFAULT 1 AFTER auto_create_user");
        ensureColumn("wecom_config", "group_webhook_url",
                "ALTER TABLE wecom_config ADD COLUMN group_webhook_url VARCHAR(500) NULL AFTER oauth_redirect_uri");
        ensureColumn("wecom_config", "aibot_enabled",
                "ALTER TABLE wecom_config ADD COLUMN aibot_enabled TINYINT(1) NOT NULL DEFAULT 0 AFTER group_webhook_url");
        ensureColumn("wecom_config", "aibot_id",
                "ALTER TABLE wecom_config ADD COLUMN aibot_id VARCHAR(128) NULL AFTER aibot_enabled");
        ensureColumn("wecom_config", "aibot_secret",
                "ALTER TABLE wecom_config ADD COLUMN aibot_secret VARCHAR(255) NULL AFTER aibot_id");
        try {
            jdbc.execute("ALTER TABLE `user` MODIFY COLUMN `phone` VARCHAR(20) COLLATE utf8mb4_unicode_ci NULL COMMENT '手机号（企微同步可为空）'");
        } catch (Exception ignored) { }
    }

    private void ensureColumn(String table, String column, String alterSql) {
        try {
            Integer exists = jdbc.queryForObject("""
                    SELECT COUNT(*) FROM information_schema.COLUMNS
                    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ? AND COLUMN_NAME = ?
                    """, Integer.class, table, column);
            if (exists == null || exists == 0) {
                jdbc.execute(alterSql);
            }
        } catch (Exception ignored) { }
    }
}
