package com.javaee.documentservice.service;

import com.javaee.common.exception.BusinessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Enterprise department tree and user-department assignment.
 * Used both by manual admin configuration and WeCom directory synchronization.
 */
@Service
public class DepartmentService {
    private final JdbcTemplate jdbc;

    public DepartmentService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Map<String, Object>> listAll() {
        return jdbc.query("""
                SELECT d.id, d.name, d.parent_id AS parentId, d.wecom_dept_id AS wecomDeptId,
                       d.sort_order AS sortOrder, d.status, d.created_at AS createdAt, d.updated_at AS updatedAt,
                       (SELECT COUNT(*) FROM `user` u WHERE u.dept_id = d.id AND u.status = 1) AS memberCount
                FROM sys_department d
                WHERE d.status = 1
                ORDER BY d.sort_order ASC, d.created_at ASC
                """, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getString("id"));
            row.put("name", rs.getString("name"));
            row.put("parentId", rs.getString("parentId"));
            row.put("wecomDeptId", rs.getObject("wecomDeptId"));
            row.put("sortOrder", rs.getInt("sortOrder"));
            row.put("status", rs.getInt("status"));
            row.put("memberCount", rs.getInt("memberCount"));
            row.put("createdAt", rs.getTimestamp("createdAt"));
            row.put("updatedAt", rs.getTimestamp("updatedAt"));
            return row;
        });
    }

    public Map<String, Object> create(Map<String, Object> body) {
        String name = requiredText(body.get("name"), "部门名称", 128);
        String parentId = optionalText(body.get("parentId"), 64);
        int sortOrder = parseInt(body.get("sortOrder"), 0);
        if (parentId != null && !exists(parentId)) {
            throw new BusinessException("上级部门不存在");
        }
        String id = "dept-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        jdbc.update("""
                INSERT INTO sys_department (id, name, parent_id, sort_order, status)
                VALUES (?, ?, ?, ?, 1)
                """, id, name, parentId, sortOrder);
        return getById(id);
    }

    public Map<String, Object> update(String id, Map<String, Object> body) {
        if (!exists(id)) throw new BusinessException("部门不存在");
        if (body.containsKey("name")) {
            String name = requiredText(body.get("name"), "部门名称", 128);
            jdbc.update("UPDATE sys_department SET name=? WHERE id=?", name, id);
        }
        if (body.containsKey("parentId")) {
            String parentId = optionalText(body.get("parentId"), 64);
            if (id.equals(parentId)) throw new BusinessException("上级部门不能是自身");
            if (parentId != null && !exists(parentId)) throw new BusinessException("上级部门不存在");
            jdbc.update("UPDATE sys_department SET parent_id=? WHERE id=?", parentId, id);
        }
        if (body.containsKey("sortOrder")) {
            jdbc.update("UPDATE sys_department SET sort_order=? WHERE id=?", parseInt(body.get("sortOrder"), 0), id);
        }
        return getById(id);
    }

    @Transactional
    public void delete(String id) {
        if (!exists(id)) throw new BusinessException("部门不存在");
        jdbc.update("UPDATE `user` SET dept_id=NULL WHERE dept_id=?", id);
        jdbc.update("DELETE FROM kb_permission WHERE subject_type='DEPT' AND subject_id=?", id);
        jdbc.update("UPDATE sys_department SET status=0 WHERE id=?", id);
    }

    public void assignUserDepartment(Long userId, String deptId) {
        String normalized = optionalText(deptId, 64);
        if (normalized != null && !exists(normalized)) {
            throw new BusinessException("目标部门不存在");
        }
        int updated = jdbc.update("UPDATE `user` SET dept_id=? WHERE id=?", normalized, userId);
        if (updated == 0) throw new BusinessException("用户不存在");
    }

    public List<Map<String, Object>> listUsersWithDepartment() {
        return jdbc.query("""
                SELECT u.id, u.username, u.nickname, u.role, u.status, u.dept_id AS deptId,
                       u.wecom_user_id AS wecomUserId, d.name AS deptName
                FROM `user` u
                LEFT JOIN sys_department d ON d.id = u.dept_id
                ORDER BY u.id ASC
                """, (rs, n) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getObject("id"));
            row.put("username", rs.getString("username"));
            row.put("nickname", rs.getString("nickname"));
            row.put("role", rs.getString("role"));
            row.put("status", rs.getInt("status"));
            row.put("deptId", rs.getString("deptId"));
            row.put("deptName", rs.getString("deptName"));
            row.put("wecomUserId", rs.getString("wecomUserId"));
            return row;
        });
    }

    public Map<String, Object> getById(String id) {
        List<Map<String, Object>> rows = jdbc.query(
                "SELECT id, name, parent_id AS parentId, wecom_dept_id AS wecomDeptId, sort_order AS sortOrder, status FROM sys_department WHERE id=?",
                (rs, n) -> {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", rs.getString("id"));
                    row.put("name", rs.getString("name"));
                    row.put("parentId", rs.getString("parentId"));
                    row.put("wecomDeptId", rs.getObject("wecomDeptId"));
                    row.put("sortOrder", rs.getInt("sortOrder"));
                    row.put("status", rs.getInt("status"));
                    return row;
                }, id);
        if (rows.isEmpty()) throw new BusinessException("部门不存在");
        return rows.get(0);
    }

    public boolean exists(String id) {
        Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM sys_department WHERE id=? AND status=1", Integer.class, id);
        return c != null && c > 0;
    }

    private String requiredText(Object raw, String label, int max) {
        String text = raw == null ? "" : String.valueOf(raw).trim();
        if (text.isEmpty()) throw new BusinessException(label + "不能为空");
        if (text.length() > max) throw new BusinessException(label + "不能超过" + max + "个字符");
        return text;
    }

    private String optionalText(Object raw, int max) {
        String text = raw == null ? "" : String.valueOf(raw).trim();
        if (text.isEmpty()) return null;
        if (text.length() > max) throw new BusinessException("内容不能超过" + max + "个字符");
        return text;
    }

    private int parseInt(Object raw, int fallback) {
        if (raw == null) return fallback;
        if (raw instanceof Number n) return n.intValue();
        try { return Integer.parseInt(String.valueOf(raw).trim()); } catch (Exception e) { return fallback; }
    }
}
