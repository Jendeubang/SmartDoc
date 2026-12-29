package com.javaee.documentservice.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Creates the additive tables for knowledge bases, document governance, audit and
 * observability, and backfills the documents that existed before these features.
 *
 * All operations are idempotent. The legacy RAG index already uses the knowledge
 * base id "default", so the default knowledge base keeps that id to avoid a
 * disruptive full re-index.
 */
@Component
public class KnowledgeFeatureSchemaInitializer {
    private static final Logger log = LoggerFactory.getLogger(KnowledgeFeatureSchemaInitializer.class);

    private final JdbcTemplate jdbc;

    public KnowledgeFeatureSchemaInitializer(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void init() {
        createKnowledgeBaseTable();
        createDepartmentAndPermissionTables();
        createKbFolderTables();
        createInfoHubSpaceTables();
        addUserEnterpriseColumns();
        addDocumentColumn();
        createGovernanceTable();
        createAuditTable();
        addHybridEmbeddingColumns();
        createMonitoringTables();
        seedDefaultEnterpriseSpace();
        ensureEnterpriseAdvancedTables();
        backfillDocuments();
        log.info("知识库、企业空间(4表)、FAQ专库、图谱与文档治理数据表已就绪");
    }

    private void ensureEnterpriseAdvancedTables() {
        try {
            ensureColumnExists("knowledge_base", "kb_type",
                    "ALTER TABLE knowledge_base ADD COLUMN kb_type VARCHAR(16) NOT NULL DEFAULT 'document' AFTER description");
            ensureColumnExists("knowledge_base", "manager_user_ids_json",
                    "ALTER TABLE knowledge_base ADD COLUMN manager_user_ids_json VARCHAR(1000) NULL AFTER owner_user_id");
            ensureColumnExists("knowledge_base", "reviewer_user_ids_json",
                    "ALTER TABLE knowledge_base ADD COLUMN reviewer_user_ids_json VARCHAR(1000) NULL AFTER manager_user_ids_json");
            ensureColumnExists("knowledge_base", "editor_user_ids_json",
                    "ALTER TABLE knowledge_base ADD COLUMN editor_user_ids_json VARCHAR(1000) NULL AFTER reviewer_user_ids_json");
            ensureColumnExists("knowledge_base", "deleter_user_ids_json",
                    "ALTER TABLE knowledge_base ADD COLUMN deleter_user_ids_json VARCHAR(1000) NULL AFTER editor_user_ids_json");
            ensureColumnExists("document", "content_hash",
                    "ALTER TABLE document ADD COLUMN content_hash VARCHAR(64) NULL AFTER file_id, ADD INDEX idx_doc_kb_hash (knowledge_base_id, content_hash)");
            ensureColumnExists("document", "source_url",
                    "ALTER TABLE document ADD COLUMN source_url VARCHAR(1000) NULL AFTER content_hash");
            ensureColumnExists("kb_folder", "approval_required",
                    "ALTER TABLE kb_folder ADD COLUMN approval_required TINYINT(1) NOT NULL DEFAULT 0 AFTER permission_mode");
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS sys_page_acl_policy (
                      id VARCHAR(32) NOT NULL PRIMARY KEY,
                      policy_json MEDIUMTEXT NOT NULL,
                      updated_by BIGINT NULL,
                      updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS kb_folder_approval_request (
                      id VARCHAR(64) NOT NULL PRIMARY KEY,
                      knowledge_base_id VARCHAR(64) NOT NULL,
                      folder_id VARCHAR(64) NULL,
                      document_id VARCHAR(64) NOT NULL,
                      document_title VARCHAR(255) NULL,
                      action_type VARCHAR(16) NOT NULL,
                      status VARCHAR(16) NOT NULL DEFAULT 'pending',
                      requester_user_id BIGINT NOT NULL,
                      requester_name VARCHAR(128) NULL,
                      reviewer_user_id BIGINT NULL,
                      reviewer_name VARCHAR(128) NULL,
                      reason VARCHAR(500) NULL,
                      created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      reviewed_at DATETIME NULL,
                      INDEX idx_far_status (status, created_at),
                      INDEX idx_far_kb (knowledge_base_id, folder_id)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS kb_faq_entry (
                      id VARCHAR(64) NOT NULL PRIMARY KEY,
                      knowledge_base_id VARCHAR(64) NOT NULL,
                      standard_question VARCHAR(500) NOT NULL,
                      similar_questions_json TEXT NULL,
                      negative_questions_json TEXT NULL,
                      answer TEXT NOT NULL,
                      category VARCHAR(64) NULL,
                      direct_hit_enabled TINYINT(1) NOT NULL DEFAULT 1,
                      hit_count INT NOT NULL DEFAULT 0,
                      status TINYINT(1) NOT NULL DEFAULT 1,
                      created_by BIGINT NULL,
                      created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                      INDEX idx_faq_kb_status (knowledge_base_id, status),
                      INDEX idx_faq_updated (updated_at)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS kb_entity (
                      id VARCHAR(64) NOT NULL PRIMARY KEY,
                      knowledge_base_id VARCHAR(64) NOT NULL,
                      name VARCHAR(128) NOT NULL,
                      entity_type VARCHAR(32) NOT NULL DEFAULT 'CONCEPT',
                      description VARCHAR(500) NULL,
                      source_doc_id VARCHAR(64) NULL,
                      weight INT NOT NULL DEFAULT 1,
                      created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      UNIQUE KEY uk_kb_entity_name (knowledge_base_id, name),
                      INDEX idx_kb_entity_kb (knowledge_base_id, weight)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS kb_relation (
                      id VARCHAR(64) NOT NULL PRIMARY KEY,
                      knowledge_base_id VARCHAR(64) NOT NULL,
                      source_entity VARCHAR(128) NOT NULL,
                      relation_type VARCHAR(64) NOT NULL,
                      target_entity VARCHAR(128) NOT NULL,
                      evidence VARCHAR(500) NULL,
                      source_doc_id VARCHAR(64) NULL,
                      created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      INDEX idx_kb_rel_kb (knowledge_base_id),
                      INDEX idx_kb_rel_src (knowledge_base_id, source_entity),
                      INDEX idx_kb_rel_tgt (knowledge_base_id, target_entity)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
            jdbc.execute("""
                    CREATE TABLE IF NOT EXISTS ai_agent_preset (
                      id VARCHAR(64) NOT NULL PRIMARY KEY,
                      name VARCHAR(100) NOT NULL,
                      description VARCHAR(300) NULL,
                      icon VARCHAR(32) NOT NULL DEFAULT 'ChatDotRound',
                      system_prompt TEXT NOT NULL,
                      default_kb_id VARCHAR(64) NULL,
                      default_space_id VARCHAR(64) NULL,
                      temperature DECIMAL(3,2) NOT NULL DEFAULT 0.20,
                      web_search_enabled TINYINT(1) NOT NULL DEFAULT 0,
                      is_builtin TINYINT(1) NOT NULL DEFAULT 0,
                      created_by BIGINT NULL,
                      created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                    """);
        } catch (Exception e) {
            log.debug("初始化扩展表跳过: {}", e.getMessage());
        }
    }

    private void ensureColumnExists(String table, String column, String alterSql) {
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

    private void createKnowledgeBaseTable() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS knowledge_base (
                  id VARCHAR(64) NOT NULL PRIMARY KEY,
                  name VARCHAR(128) NOT NULL,
                  description VARCHAR(500) NULL,
                  owner_user_id BIGINT NULL,
                  visibility VARCHAR(20) NOT NULL DEFAULT 'PRIVATE',
                  sensitivity_level VARCHAR(20) NOT NULL DEFAULT 'INTERNAL',
                  review_required TINYINT(1) NOT NULL DEFAULT 0,
                  reindex_required TINYINT(1) NOT NULL DEFAULT 0,
                  deleted TINYINT(1) NOT NULL DEFAULT 0,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                  INDEX idx_kb_owner (owner_user_id),
                  INDEX idx_kb_deleted (deleted, updated_at)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                """);
    }

    private void createDepartmentAndPermissionTables() {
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
                CREATE TABLE IF NOT EXISTS kb_permission (
                  id VARCHAR(64) NOT NULL PRIMARY KEY,
                  knowledge_base_id VARCHAR(64) NOT NULL,
                  subject_type VARCHAR(16) NOT NULL,
                  subject_id VARCHAR(64) NOT NULL,
                  role VARCHAR(16) NOT NULL DEFAULT 'viewer',
                  created_by BIGINT NULL,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  UNIQUE KEY uk_kb_subject (knowledge_base_id, subject_type, subject_id),
                  INDEX idx_kb_perm_subject (subject_type, subject_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                """);
    }

    private void createKbFolderTables() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS kb_folder (
                  id VARCHAR(64) NOT NULL PRIMARY KEY,
                  knowledge_base_id VARCHAR(64) NOT NULL,
                  parent_id VARCHAR(64) NULL,
                  name VARCHAR(128) NOT NULL,
                  permission_mode VARCHAR(20) NOT NULL DEFAULT 'INHERIT',
                  sort_order INT NOT NULL DEFAULT 0,
                  created_by BIGINT NULL,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                  INDEX idx_kb_folder_kb (knowledge_base_id, parent_id, sort_order),
                  INDEX idx_kb_folder_mode (knowledge_base_id, permission_mode)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS kb_folder_permission (
                  id VARCHAR(64) NOT NULL PRIMARY KEY,
                  folder_id VARCHAR(64) NOT NULL,
                  subject_type VARCHAR(16) NOT NULL,
                  subject_id VARCHAR(64) NOT NULL,
                  role VARCHAR(16) NOT NULL DEFAULT 'viewer',
                  created_by BIGINT NULL,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  UNIQUE KEY uk_folder_subject (folder_id, subject_type, subject_id),
                  INDEX idx_folder_perm_subject (subject_type, subject_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                """);
        try {
            Integer idx = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='document' AND INDEX_NAME='idx_document_kb_folder'",
                    Integer.class);
            if (idx == null || idx == 0) {
                jdbc.execute("ALTER TABLE document ADD INDEX idx_document_kb_folder (knowledge_base_id, folder_id)");
            }
        } catch (Exception ignored) { }
    }

    private void createInfoHubSpaceTables() {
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
    }

    private void addUserEnterpriseColumns() {
        addColumnIfMissing("user", "dept_id", "ALTER TABLE `user` ADD COLUMN dept_id VARCHAR(64) NULL");
        addColumnIfMissing("user", "wecom_user_id", "ALTER TABLE `user` ADD COLUMN wecom_user_id VARCHAR(128) NULL");
        addColumnIfMissing("user", "wecom_status", "ALTER TABLE `user` ADD COLUMN wecom_status TINYINT(1) NULL");
    }

    private void addHybridEmbeddingColumns() {
        addColumnIfMissing("hybrid_routing_config", "local_embedding_model",
                "ALTER TABLE hybrid_routing_config ADD COLUMN local_embedding_model VARCHAR(128) NOT NULL DEFAULT 'qwen2.5:3b'");
        addColumnIfMissing("hybrid_routing_config", "local_embedding_base_url",
                "ALTER TABLE hybrid_routing_config ADD COLUMN local_embedding_base_url VARCHAR(255) NOT NULL DEFAULT 'http://host.docker.internal:11434'");
        addColumnIfMissing("hybrid_routing_config", "local_embedding_required",
                "ALTER TABLE hybrid_routing_config ADD COLUMN local_embedding_required TINYINT(1) NOT NULL DEFAULT 0");
        jdbc.update("""
                UPDATE hybrid_routing_config
                SET local_embedding_model='qwen2.5:3b', local_embedding_required=0
                WHERE id=1 AND updated_by IS NULL AND local_embedding_model='bge-m3:latest'
                """);
    }

    private void addColumnIfMissing(String table, String column, String alterSql) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME=? AND COLUMN_NAME=?",
                Integer.class, table, column);
        if (count == null || count == 0) {
            jdbc.execute(alterSql);
        }
    }

    private void addDocumentColumn() {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='document' AND COLUMN_NAME='knowledge_base_id'",
                Integer.class);
        if (count == null || count == 0) {
            jdbc.execute("ALTER TABLE document ADD COLUMN knowledge_base_id VARCHAR(64) NULL COMMENT '所属知识库ID' AFTER user_id");
        }
        Integer indexCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='document' AND INDEX_NAME='idx_document_kb'",
                Integer.class);
        if (indexCount == null || indexCount == 0) {
            jdbc.execute("ALTER TABLE document ADD INDEX idx_document_kb (knowledge_base_id)");
        }
    }

    private void createGovernanceTable() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS document_governance (
                  id VARCHAR(64) NOT NULL PRIMARY KEY,
                  document_id VARCHAR(64) NOT NULL,
                  knowledge_base_id VARCHAR(64) NULL,
                  doc_no VARCHAR(100) NOT NULL,
                  doc_version VARCHAR(32) NOT NULL,
                  status VARCHAR(20) NOT NULL DEFAULT 'draft',
                  owner_user_id BIGINT NULL,
                  effective_from DATE NULL,
                  effective_to DATE NULL,
                  reviewed_by BIGINT NULL,
                  reviewed_at DATETIME NULL,
                  published_at DATETIME NULL,
                  reject_reason VARCHAR(500) NULL,
                  deactivate_reason VARCHAR(500) NULL,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                  UNIQUE KEY uk_gov_document (document_id),
                  INDEX idx_gov_kb_status (knowledge_base_id, status),
                  INDEX idx_gov_expiry (status, effective_to),
                  INDEX idx_gov_doc_no (doc_no, status)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                """);
    }

    private void createAuditTable() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS sys_audit_log (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                  actor_user_id BIGINT NULL,
                  actor_name VARCHAR(128) NULL,
                  actor_role VARCHAR(32) NULL,
                  action VARCHAR(100) NOT NULL,
                  target_type VARCHAR(40) NULL,
                  target_id VARCHAR(100) NULL,
                  request_method VARCHAR(12) NULL,
                  request_path VARCHAR(500) NULL,
                  client_ip VARCHAR(128) NULL,
                  outcome VARCHAR(20) NOT NULL DEFAULT 'success',
                  detail_json LONGTEXT NULL,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  INDEX idx_audit_created (created_at),
                  INDEX idx_audit_actor (actor_user_id),
                  INDEX idx_audit_action (action)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS hybrid_routing_config (
                  id INT NOT NULL PRIMARY KEY,
                  cloud_enabled TINYINT(1) NOT NULL DEFAULT 1,
                  cloud_allowed_max_level VARCHAR(20) NOT NULL DEFAULT 'INTERNAL',
                  local_chat_model VARCHAR(128) NOT NULL DEFAULT 'qwen2.5:3b',
                  local_chat_base_url VARCHAR(255) NOT NULL DEFAULT 'http://host.docker.internal:11434',
                  updated_by BIGINT NULL,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                """);
        jdbc.update("""
                INSERT IGNORE INTO hybrid_routing_config
                  (id, cloud_enabled, cloud_allowed_max_level, local_chat_model, local_chat_base_url)
                VALUES (1, 1, 'INTERNAL', 'qwen2.5:3b', 'http://host.docker.internal:11434')
                """);
    }

    private void createMonitoringTables() {
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS ai_rag_trace (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                  trace_id VARCHAR(64) NOT NULL,
                  user_id BIGINT NULL,
                  conversation_id VARCHAR(64) NULL,
                  knowledge_base_id VARCHAR(64) NULL,
                  question LONGTEXT NULL,
                  answer LONGTEXT NULL,
                  status VARCHAR(20) NOT NULL DEFAULT 'running',
                  duration_ms BIGINT NOT NULL DEFAULT 0,
                  prompt_tokens INT NOT NULL DEFAULT 0,
                  completion_tokens INT NOT NULL DEFAULT 0,
                  cost_cny DECIMAL(14,6) NOT NULL DEFAULT 0,
                  route_provider VARCHAR(20) NULL,
                  sensitivity_level VARCHAR(20) NULL,
                  model_name VARCHAR(128) NULL,
                  error_stage VARCHAR(40) NULL,
                  error_message VARCHAR(1000) NULL,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  UNIQUE KEY uk_trace_id (trace_id),
                  INDEX idx_trace_created (created_at),
                  INDEX idx_trace_kb (knowledge_base_id, created_at),
                  INDEX idx_trace_status (status, created_at)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS kb_chat_conversation (
                  id VARCHAR(64) NOT NULL PRIMARY KEY,
                  user_id BIGINT NOT NULL,
                  knowledge_base_id VARCHAR(64) NULL,
                  title VARCHAR(200) NOT NULL DEFAULT '新对话',
                  status VARCHAR(20) NOT NULL DEFAULT 'active',
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                  INDEX idx_kb_chat_user (user_id, status, updated_at)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS kb_chat_message (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                  conversation_id VARCHAR(64) NOT NULL,
                  role VARCHAR(20) NOT NULL,
                  content LONGTEXT NOT NULL,
                  sources_json LONGTEXT NULL,
                  trace_id VARCHAR(64) NULL,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  INDEX idx_kb_msg_conversation (conversation_id, id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS wecom_bot_session (
                  wecom_user_id VARCHAR(128) NOT NULL,
                  chat_id VARCHAR(128) NOT NULL DEFAULT 'direct',
                  conversation_id VARCHAR(64) NULL,
                  knowledge_base_id VARCHAR(64) NOT NULL DEFAULT 'default',
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                  PRIMARY KEY (wecom_user_id, chat_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS qa_feedback (
                  id VARCHAR(64) NOT NULL PRIMARY KEY,
                  trace_id VARCHAR(64) NULL,
                  conversation_id VARCHAR(64) NULL,
                  knowledge_base_id VARCHAR(64) NOT NULL DEFAULT 'default',
                  user_id BIGINT NULL,
                  channel VARCHAR(20) NOT NULL DEFAULT 'web',
                  rating VARCHAR(16) NOT NULL,
                  category VARCHAR(40) NULL,
                  question LONGTEXT NULL,
                  original_answer LONGTEXT NULL,
                  correction LONGTEXT NULL,
                  status VARCHAR(20) NOT NULL DEFAULT 'open',
                  promoted_document_id VARCHAR(64) NULL,
                  resolved_by BIGINT NULL,
                  resolved_at DATETIME NULL,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                  INDEX idx_qa_fb_status (status, created_at),
                  INDEX idx_qa_fb_kb (knowledge_base_id, rating),
                  INDEX idx_qa_fb_trace (trace_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS wecom_alert_log (
                  id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
                  alert_type VARCHAR(40) NOT NULL,
                  tier VARCHAR(20) NOT NULL DEFAULT 'info',
                  target_id VARCHAR(128) NULL,
                  recipients VARCHAR(500) NULL,
                  title VARCHAR(200) NOT NULL,
                  content TEXT NULL,
                  delivered TINYINT(1) NOT NULL DEFAULT 0,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  INDEX idx_wecom_alert_created (created_at),
                  INDEX idx_wecom_alert_type (alert_type, tier)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS open_api_key (
                  id VARCHAR(64) NOT NULL PRIMARY KEY,
                  name VARCHAR(128) NOT NULL,
                  key_prefix VARCHAR(24) NOT NULL,
                  key_hash VARCHAR(64) NOT NULL,
                  scopes VARCHAR(255) NOT NULL DEFAULT 'retrieve,chat',
                  allowed_kb_ids TEXT NOT NULL,
                  rate_limit_rpm INT NOT NULL DEFAULT 60,
                  status TINYINT(1) NOT NULL DEFAULT 1,
                  expires_at DATETIME NULL,
                  last_used_at DATETIME NULL,
                  created_by BIGINT NULL,
                  created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  UNIQUE KEY uk_open_api_key_hash (key_hash),
                  INDEX idx_open_api_status (status, created_at)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS open_api_external_doc (
                  api_key_id VARCHAR(64) NOT NULL,
                  external_id VARCHAR(128) NOT NULL,
                  knowledge_base_id VARCHAR(64) NOT NULL,
                  document_id VARCHAR(64) NOT NULL,
                  updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                  PRIMARY KEY (api_key_id, external_id),
                  INDEX idx_open_ext_doc (document_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci
                """);
    }

    private void seedDefaultKnowledgeBase() {
        jdbc.update("""
                INSERT IGNORE INTO knowledge_base
                  (id, name, description, owner_user_id, visibility, sensitivity_level, review_required)
                VALUES
                  ('default', '默认知识库', '用于收纳历史文档以及未指定知识库的文档', NULL, 'ORGANIZATION', 'INTERNAL', 0)
                """);
    }

    private void seedDefaultEnterpriseSpace() {
        try {
            List<Long> admins = jdbc.query(
                    "SELECT id FROM `user` WHERE LOWER(role)='admin' AND status=1 ORDER BY id ASC LIMIT 1",
                    (rs, n) -> rs.getLong("id"));
            if (admins.isEmpty()) {
                // Fresh database: wait for first registrant to become admin and initialize the primary enterprise space.
                return;
            }
            Long primaryAdminId = admins.get(0);
            Integer spaceCount = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM kb_space WHERE deleted_at IS NULL", Integer.class);
            if (spaceCount == null || spaceCount == 0) {
                String code = java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
                jdbc.update("""
                        INSERT INTO kb_space
                          (id, name, description, owner_user_id, invite_code, invite_code_expires_at,
                           invite_code_validity_days, default_member_role, require_approval, member_limit, is_primary)
                        VALUES
                          ('space-default', '企业默认空间', '系统默认企业知识空间，支持通过邀请链接邀请成员注册加入', ?, ?,
                           DATE_ADD(NOW(), INTERVAL 30 DAY), 30, 'viewer', 0, 0, 1)
                        """, primaryAdminId, code);
                jdbc.update("""
                        INSERT IGNORE INTO kb_space_member (id, space_id, user_id, role)
                        SELECT CONCAT('spm-', REPLACE(UUID(), '-', '')), 'space-default', id,
                               CASE WHEN LOWER(role)='admin' THEN 'admin' ELSE 'viewer' END
                        FROM `user` WHERE status=1
                        """);
            }
        } catch (Exception ignored) { }
    }

    private void backfillDocuments() {
        List<String> fallbackRows = jdbc.query(
                "SELECT id FROM knowledge_base WHERE deleted=0 ORDER BY CASE WHEN visibility='ORGANIZATION' THEN 0 ELSE 1 END, updated_at DESC LIMIT 1",
                (rs, n) -> rs.getString("id"));
        if (!fallbackRows.isEmpty()) {
            String fallbackKbId = fallbackRows.get(0);
            jdbc.update("UPDATE document SET knowledge_base_id=? WHERE knowledge_base_id IS NULL OR knowledge_base_id=''", fallbackKbId);
        }
        String fallbackExpr = fallbackRows.isEmpty() ? "NULL" : "'" + fallbackRows.get(0).replace("'", "") + "'";
        jdbc.update("""
                INSERT IGNORE INTO document_governance
                  (id, document_id, knowledge_base_id, doc_no, doc_version, status, published_at, created_at, updated_at)
                SELECT CONCAT('gov-', REPLACE(UUID(), '-', '')),
                       d.id,
                       COALESCE(NULLIF(d.knowledge_base_id, ''), %s),
                       CONCAT('DOC-', UPPER(LEFT(REPLACE(d.id, '-', ''), 8))),
                       'A/0',
                       'published',
                       COALESCE(d.create_time, NOW()),
                       COALESCE(d.create_time, NOW()),
                       NOW()
                FROM document d
                LEFT JOIN document_governance g ON g.document_id = d.id
                WHERE g.document_id IS NULL
                """.formatted(fallbackExpr));
    }
}
