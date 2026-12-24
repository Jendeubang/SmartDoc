package com.javaee.documentservice.service;

import com.javaee.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Knowledge base metadata and membership. Document read access remains enforced
 * by document_access; this service only decides who can see and administer a
 * knowledge base.
 */
@Service
public class KnowledgeBaseService {
    private static final Set<String> VISIBILITIES = Set.of("PRIVATE", "ORGANIZATION");
    private static final Set<String> LEVELS = Set.of("PUBLIC", "INTERNAL", "SENSITIVE", "RESTRICTED");

    private final JdbcTemplate jdbc;

    public KnowledgeBaseService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private final RowMapper<Map<String, Object>> mapper = new RowMapper<>() {
        @Override
        public Map<String, Object> mapRow(ResultSet rs, int rowNum) throws SQLException {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getString("id"));
            row.put("name", rs.getString("name"));
            row.put("description", rs.getString("description"));
            row.put("ownerUserId", rs.getObject("owner_user_id"));
            row.put("visibility", rs.getString("visibility"));
            row.put("sensitivityLevel", rs.getString("sensitivity_level"));
            row.put("reviewRequired", rs.getBoolean("review_required"));
            row.put("reindexRequired", rs.getBoolean("reindex_required"));
            row.put("createdAt", rs.getTimestamp("created_at"));
            row.put("updatedAt", rs.getTimestamp("updated_at"));
            return row;
        }
    };

    public List<Map<String, Object>> listAccessible(Long userId, boolean admin) {
        String sql = """
                SELECT * FROM knowledge_base
                WHERE deleted=0 AND (?=1 OR owner_user_id=? OR visibility='ORGANIZATION')
                ORDER BY CASE WHEN id='default' THEN 0 ELSE 1 END, updated_at DESC
                """;
        List<Map<String, Object>> rows = jdbc.query(sql, mapper, admin ? 1 : 0, userId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            row.put("documentCount", countAccessibleDocuments(String.valueOf(row.get("id")), userId, admin));
            row.put("canManage", admin || String.valueOf(userId).equals(String.valueOf(row.get("ownerUserId"))));
            out.add(row);
        }
        return out;
    }

    public Map<String, Object> getAccessible(String id, Long userId, boolean admin) {
        Map<String, Object> kb = getAny(id);
        if (kb == null || Boolean.TRUE.equals(jdbc.queryForObject("SELECT deleted=1 FROM knowledge_base WHERE id=?", Boolean.class, id))) {
            throw new BusinessException("知识库不存在");
        }
        boolean visible = admin
                || String.valueOf(userId).equals(String.valueOf(kb.get("ownerUserId")))
                || "ORGANIZATION".equals(String.valueOf(kb.get("visibility")));
        if (!visible) throw new BusinessException("无权访问该知识库");
        kb.put("documentCount", countAccessibleDocuments(id, userId, admin));
        kb.put("canManage", admin || String.valueOf(userId).equals(String.valueOf(kb.get("ownerUserId"))));
        return kb;
    }

    public Map<String, Object> getAny(String id) {
        try {
            return jdbc.queryForObject("SELECT * FROM knowledge_base WHERE id=?", mapper, id);
        } catch (Exception notFound) {
            return null;
        }
    }

    public boolean existsActive(String id) {
        Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM knowledge_base WHERE id=? AND deleted=0", Integer.class, id);
        return c != null && c > 0;
    }

    public boolean requiresReview(String id) {
        if (id == null || id.isBlank()) return false;
        List<Boolean> values = jdbc.query("SELECT review_required FROM knowledge_base WHERE id=? AND deleted=0",
                (rs, n) -> rs.getBoolean(1), id);
        return !values.isEmpty() && values.get(0);
    }

    public String sensitivityOf(String id) {
        if (id == null || id.isBlank()) return "INTERNAL";
        List<String> values = jdbc.query("SELECT sensitivity_level FROM knowledge_base WHERE id=?", (rs, n) -> rs.getString(1), id);
        return values.isEmpty() || values.get(0) == null ? "INTERNAL" : values.get(0);
    }

    public boolean isOrganizationVisible(String id) {
        List<String> values = jdbc.query("SELECT visibility FROM knowledge_base WHERE id=?", (rs, n) -> rs.getString(1), id);
        return !values.isEmpty() && "ORGANIZATION".equals(values.get(0));
    }

    public Map<String, Object> create(Map<String, Object> body, Long userId) {
        String name = requiredName(body.get("name"));
        String description = optionalText(body.get("description"), 500);
        String visibility = normalizeChoice(body.get("visibility"), VISIBILITIES, "PRIVATE", "可见范围");
        String level = normalizeChoice(body.get("sensitivityLevel"), LEVELS, "INTERNAL", "密级");
        boolean review = asBool(body.get("reviewRequired"));
        String id = "kb-" + UUID.randomUUID().toString().replace("-", "");
        jdbc.update("""
                INSERT INTO knowledge_base (id, name, description, owner_user_id, visibility, sensitivity_level, review_required)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, id, name, description, userId, visibility, level, review ? 1 : 0);
        return getAny(id);
    }

    @Transactional
    public Map<String, Object> update(String id, Map<String, Object> body, Long userId, boolean admin) {
        Map<String, Object> before = getAccessible(id, userId, admin);
        if (!Boolean.TRUE.equals(before.get("canManage"))) throw new BusinessException("只有知识库所有者或管理员可以修改");
        if (body.containsKey("name")) {
            String name = requiredName(body.get("name"));
            jdbc.update("UPDATE knowledge_base SET name=? WHERE id=?", name, id);
        }
        if (body.containsKey("description")) {
            jdbc.update("UPDATE knowledge_base SET description=? WHERE id=?", optionalText(body.get("description"), 500), id);
        }
        String visibility = before.get("visibility") == null ? null : String.valueOf(before.get("visibility"));
        if (body.containsKey("visibility")) {
            visibility = normalizeChoice(body.get("visibility"), VISIBILITIES, visibility, "可见范围");
            jdbc.update("UPDATE knowledge_base SET visibility=? WHERE id=?", visibility, id);
        }
        if (body.containsKey("reviewRequired")) {
            jdbc.update("UPDATE knowledge_base SET review_required=? WHERE id=?", asBool(body.get("reviewRequired")) ? 1 : 0, id);
        }
        String oldLevel = String.valueOf(before.get("sensitivityLevel"));
        String newLevel = oldLevel;
        if (body.containsKey("sensitivityLevel")) {
            newLevel = normalizeChoice(body.get("sensitivityLevel"), LEVELS, oldLevel, "密级");
        }
        boolean crossesRouteBoundary = isLocalOnlyLevel(oldLevel) != isLocalOnlyLevel(newLevel);
        if (body.containsKey("sensitivityLevel") || crossesRouteBoundary) {
            int reindexRequired = (crossesRouteBoundary && !newLevel.equals(oldLevel))
                    ? 1 : (Boolean.TRUE.equals(before.get("reindexRequired")) ? 1 : 0);
            jdbc.update("UPDATE knowledge_base SET sensitivity_level=?, reindex_required=? WHERE id=?",
                    newLevel, reindexRequired, id);
        }
        return getAny(id);
    }

    @Transactional
    public void delete(String id, Long userId, boolean admin) {
        if ("default".equals(id)) throw new BusinessException("默认知识库不能删除");
        Map<String, Object> kb = getAccessible(id, userId, admin);
        if (!Boolean.TRUE.equals(kb.get("canManage"))) throw new BusinessException("只有知识库所有者或管理员可以删除");
        jdbc.update("UPDATE document SET knowledge_base_id='default' WHERE knowledge_base_id=?", id);
        jdbc.update("UPDATE document_governance SET knowledge_base_id='default' WHERE knowledge_base_id=?", id);
        jdbc.update("UPDATE knowledge_base SET deleted=1, review_required=0 WHERE id=?", id);
    }

    public void markReindexed(String id, Long userId, boolean admin) {
        Map<String, Object> kb = getAccessible(id, userId, admin);
        if (!Boolean.TRUE.equals(kb.get("canManage"))) throw new BusinessException("只有知识库所有者或管理员可以操作");
        jdbc.update("UPDATE knowledge_base SET reindex_required=0 WHERE id=?", id);
    }

    private int countAccessibleDocuments(String kbId, Long userId, boolean admin) {
        Integer c = jdbc.queryForObject("""
                SELECT COUNT(DISTINCT d.id) FROM document d
                LEFT JOIN document_access da ON da.document_id=d.id AND da.user_id=?
                  AND (da.expires_at IS NULL OR da.expires_at > NOW())
                WHERE d.knowledge_base_id=? AND d.status='active'
                  AND (?=1 OR d.user_id=? OR da.user_id IS NOT NULL)
                """, Integer.class, userId, kbId, admin ? 1 : 0, userId);
        return c == null ? 0 : c;
    }

    public static boolean isLocalOnlyLevel(String level) {
        return "SENSITIVE".equalsIgnoreCase(level) || "RESTRICTED".equalsIgnoreCase(level);
    }

    private String requiredName(Object value) {
        String name = value == null ? "" : String.valueOf(value).trim();
        if (name.isEmpty()) throw new BusinessException("知识库名称不能为空");
        if (name.length() > 128) throw new BusinessException("知识库名称不能超过128个字符");
        return name;
    }

    private String optionalText(Object value, int max) {
        String text = value == null ? "" : String.valueOf(value).trim();
        if (text.length() > max) throw new BusinessException("内容不能超过" + max + "个字符");
        return text.isEmpty() ? null : text;
    }

    private String normalizeChoice(Object value, Set<String> allowed, String fallback, String label) {
        String raw = value == null ? "" : String.valueOf(value).trim().toUpperCase();
        if (raw.isEmpty()) return fallback;
        if (!allowed.contains(raw)) throw new BusinessException(label + "取值无效");
        return raw;
    }

    private boolean asBool(Object value) {
        if (value instanceof Boolean b) return b;
        return value != null && ("true".equalsIgnoreCase(String.valueOf(value)) || "1".equals(String.valueOf(value)));
    }
}
