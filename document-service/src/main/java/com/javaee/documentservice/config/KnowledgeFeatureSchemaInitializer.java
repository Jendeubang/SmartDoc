package com.javaee.documentservice.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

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
        addDocumentColumn();
        createGovernanceTable();
        createAuditTable();
        createMonitoringTables();
        seedDefaultKnowledgeBase();
        backfillDocuments();
        log.info("知识库、文档治理与审计数据表已就绪");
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
    }

    private void seedDefaultKnowledgeBase() {
        jdbc.update("""
                INSERT IGNORE INTO knowledge_base
                  (id, name, description, owner_user_id, visibility, sensitivity_level, review_required)
                VALUES
                  ('default', '默认知识库', '用于收纳历史文档以及未指定知识库的文档', NULL, 'ORGANIZATION', 'INTERNAL', 0)
                """);
    }

    private void backfillDocuments() {
        jdbc.update("UPDATE document SET knowledge_base_id='default' WHERE knowledge_base_id IS NULL OR knowledge_base_id=''");
        jdbc.update("""
                INSERT IGNORE INTO document_governance
                  (id, document_id, knowledge_base_id, doc_no, doc_version, status, published_at, created_at, updated_at)
                SELECT CONCAT('gov-', REPLACE(UUID(), '-', '')),
                       d.id,
                       COALESCE(NULLIF(d.knowledge_base_id, ''), 'default'),
                       CONCAT('DOC-', UPPER(LEFT(REPLACE(d.id, '-', ''), 8))),
                       'A/0',
                       'published',
                       COALESCE(d.create_time, NOW()),
                       COALESCE(d.create_time, NOW()),
                       NOW()
                FROM document d
                LEFT JOIN document_governance g ON g.document_id = d.id
                WHERE g.document_id IS NULL
                """);
    }
}
