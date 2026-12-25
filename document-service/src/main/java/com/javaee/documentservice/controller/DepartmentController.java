package com.javaee.documentservice.controller;

import com.javaee.common.model.Result;
import com.javaee.documentservice.security.RequestUserContext;
import com.javaee.documentservice.service.AuditService;
import com.javaee.documentservice.service.DepartmentService;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/departments")
@Tag(name = "组织部门管理", description = "企业部门树与成员部门归属配置")
public class DepartmentController {
    private final DepartmentService departments;
    private final RequestUserContext users;
    private final AuditService audit;

    public DepartmentController(DepartmentService departments, RequestUserContext users, AuditService audit) {
        this.departments = departments;
        this.users = users;
        this.audit = audit;
    }

    @GetMapping
    public Result<List<Map<String, Object>>> list() {
        return Result.success(departments.listAll());
    }

    @GetMapping("/users")
    public Result<List<Map<String, Object>>> users() {
        return Result.success(departments.listUsersWithDepartment());
    }

    @PostMapping
    public Result<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        requireAdmin();
        Map<String, Object> dept = departments.create(body);
        audit.log("DEPT_CREATE", "department", String.valueOf(dept.get("id")), Map.of("name", dept.get("name")));
        return Result.success(dept);
    }

    @PutMapping("/{id}")
    public Result<Map<String, Object>> update(@PathVariable String id, @RequestBody Map<String, Object> body) {
        requireAdmin();
        Map<String, Object> dept = departments.update(id, body);
        audit.log("DEPT_UPDATE", "department", id, Map.of("name", dept.get("name")));
        return Result.success(dept);
    }

    @DeleteMapping("/{id}")
    public Result<Void> delete(@PathVariable String id) {
        requireAdmin();
        departments.delete(id);
        audit.log("DEPT_DELETE", "department", id, null);
        return Result.success();
    }

    @PutMapping("/users/{userId}")
    public Result<Void> assignUser(@PathVariable Long userId, @RequestBody Map<String, Object> body) {
        requireAdmin();
        String deptId = body.get("deptId") == null ? null : String.valueOf(body.get("deptId"));
        departments.assignUserDepartment(userId, deptId);
        audit.log("USER_DEPT_ASSIGN", "user", String.valueOf(userId),
                Map.of("deptId", deptId == null ? "" : deptId));
        return Result.success();
    }

    private void requireAdmin() {
        if (!users.isAdmin()) throw new SecurityException("仅管理员可管理部门架构");
    }
}
