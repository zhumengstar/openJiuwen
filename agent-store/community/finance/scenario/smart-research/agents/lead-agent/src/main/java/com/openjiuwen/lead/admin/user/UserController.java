/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.user;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 用户管理 Controller（系统设置内）。
 * 
 * <p>{@code /admin/users} — 用户 CRUD，绑定**多岗位**（roleIds JSON 数组，admin 角色可调，filter 已保护）。
 * 统一登录用 BCrypt 密码哈希，种子用户补默认密码，存量迁移补默认哈希。
 * 
 * <p>任一时刻用户以**一个活动岗位**操作（活动 roleId 进 JWT，不在本表存）；本表 roleIds 是用户可分配的全量岗位。
 *
 * @since v1.0.0
 */
@RestController
public class UserController {
    private static final Logger log = LoggerFactory.getLogger(UserController.class);

    private final UserRepository repo;
    private final PasswordEncoder passwordEncoder;

    @Value("${jwt.default-password:}")
    private String defaultPassword;

    public UserController(UserRepository repo, PasswordEncoder passwordEncoder) {
        this.repo = repo;
        this.passwordEncoder = passwordEncoder;
    }

    /**
     * 列表。
     *
     * @return 返回列表的结果。
     */
    @GetMapping("/admin/users")
    public List<UserEntity> list() {
        return repo.findAll();
    }

    /**
     * 按 id upsert：新 id 创建（补默认密码哈希），已有 id 字段级拷贝（保留现存密码，不 null 覆盖）。 
     *
     * @param body 请求体。
     * @return 返回处理结果。
     */
    @PostMapping("/admin/users")
    public UserEntity upsert(@RequestBody UserEntity body) {
        if (body.getId() == null || body.getId().isBlank()) {
            body.setId("u_" + Long.toString(System.currentTimeMillis(), 36));
        }
        if (body.getStatus() == null) {
            body.setStatus("active");
        }
        if (body.getRoleIds() == null) {
            body.setRoleIds("[]");
        }
        // 已有用户：字段级拷贝，保留现存 passwordHash（body 反序列化时 passwordHash 为 null，@JsonIgnore 不入）
        if (repo.existsById(body.getId())) {
            UserEntity existing = repo.findById(body.getId()).orElseThrow();
            if (body.getUsername() != null) {
                existing.setUsername(body.getUsername());
            }
            if (body.getRoleIds() != null) {
                existing.setRoleIds(body.getRoleIds());
            }
            if (body.getStatus() != null) {
                existing.setStatus(body.getStatus());
            }
            // passwordHash 保留 existing 的（不动）
            repo.save(existing);
            log.info("User updated: {} ({})", existing.getId(), existing.getUsername());
            return existing;
        }
        // 新用户：补默认密码哈希
        body.setPasswordHash(passwordEncoder.encode(defaultPassword));
        repo.save(body);
        log.info("User created: {} ({})", body.getId(), body.getUsername());
        return body;
    }

    /**
     * 更新。
     *
     * @param id ID。
     * @param body 请求体。
     * @return 返回更新的结果。
     */
    @PutMapping("/admin/users/{id}")
    public UserEntity update(@PathVariable String id, @RequestBody UserEntity body) {
        UserEntity existing = repo.findById(id).orElseThrow();
        if (body.getUsername() != null) {
            existing.setUsername(body.getUsername());
        }
        if (body.getRoleIds() != null) {
            existing.setRoleIds(body.getRoleIds());
        }
        if (body.getStatus() != null) {
            existing.setStatus(body.getStatus());
        }
        repo.save(existing);
        return existing;
    }

    /**
     * 改密码（admin 角色可调，filter 已保护 /admin/*）。 
     *
     * @param id ID。
     * @param body 请求体。
     * @return 返回处理结果。
     */
    @PostMapping("/admin/users/{id}/password")
    public Map<String, Object> changePassword(@PathVariable String id, @RequestBody Map<String, Object> body) {
        String newPassword = body.get("newPassword") == null ? null : body.get("newPassword").toString();
        if (newPassword == null || newPassword.length() < 4) {
            return Map.of("ok", false, "message", "密码至少 4 位");
        }
        UserEntity u = repo.findById(id).orElseThrow();
        u.setPasswordHash(passwordEncoder.encode(newPassword));
        repo.save(u);
        log.info("User password changed: {}", id);
        return Map.of("ok", true);
    }

    /**
     * 删除。
     *
     * @param id ID。
     * @return 返回删除的结果。
     */
    @DeleteMapping("/admin/users/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        repo.deleteById(id);
        log.info("User deleted: {}", id);
        return Map.of("ok", true);
    }

    // ===================== 首次启动 seed 演示用户 + 存量密码迁移 =====================

    /**
     * 执行 seedAndMigrate 相关逻辑。
     */
    @PostConstruct
    public void seedAndMigrate() {
        // 首次启动：种子 3 个演示用户（补 BCrypt 默认密码）。u2 演示多岗位（投研+信贷两岗）。
        if (repo.count() == 0) {
            seed("u1", "演示信贷", "[\"credit_analyst\"]", "active");
            seed("u2", "演示投研", "[\"research_analyst\",\"credit_analyst\"]", "active");
            seed("u4", "admin", "[\"admin\"]", "active");
            log.info("Seeded 3 demo users (u2 has 2 roles for multi-role demo)");
        }
        // 存量迁移：password_hash 为空补默认哈希；roleIds 为空补 "[]"（避免登录解析 NPE）
        int migrated = 0;
        for (UserEntity u : repo.findAll()) {
            if (u.getPasswordHash() == null || u.getPasswordHash().isBlank()) {
                u.setPasswordHash(passwordEncoder.encode(defaultPassword));
                repo.save(u);
                migrated++;
            }
            if (u.getRoleIds() == null || u.getRoleIds().isBlank()) {
                u.setRoleIds("[]");
                repo.save(u);
            }
        }
        if (migrated > 0) {
            log.info("Migrated {} users without password_hash to default password", migrated);
        }
    }

    private void seed(String id, String username, String roleIds, String status) {
        UserEntity u = new UserEntity();
        u.setId(id);
        u.setUsername(username);
        u.setRoleIds(roleIds);
        u.setStatus(status);
        u.setPasswordHash(passwordEncoder.encode(defaultPassword));
        repo.save(u);
    }
}
