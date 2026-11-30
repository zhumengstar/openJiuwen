/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.knowledge;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * KnowledgeBaseRegistry — 知识库注册中心（仿 McpServiceRegistry）。
 * 
 * <p>内存 L1 缓存 active 知识库（@PostConstruct 从 DB 加载），管理 API 增删改后调 reloadFromDb 刷新。
 * {@code listForRole(role)} 返回该岗位可用的知识库名列表（roles 含 role 或 roles 空=共享），
 * 供 OrchestratorController 岗位驱动下发 + 岗位管理页反向聚合。
 *
 * @since v1.0.0
 */
@Component
public class KnowledgeBaseRegistry {
    private static final Logger log = LoggerFactory.getLogger(KnowledgeBaseRegistry.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final KnowledgeBaseRepository repo;
    private final ConcurrentMap<String, KnowledgeBaseEntity> kbs = new ConcurrentHashMap<>();

    public KnowledgeBaseRegistry(KnowledgeBaseRepository repo) {
        this.repo = repo;
    }

    @PostConstruct
    void init() {
        reloadFromDb();
    }

    /**
     * 从 DB 加载到内存 L1（管理 API 增删改后调）。 
     */
    public void reloadFromDb() {
        try {
            List<KnowledgeBaseEntity> entities = repo.findByStatus("active");
            kbs.clear();
            for (KnowledgeBaseEntity e : entities) {
                kbs.put(e.getId(), e);
            }
            log.info("KnowledgeBaseRegistry: loaded {} active KBs from DB", kbs.size());
        } catch (DataAccessException e) {
            log.warn("KnowledgeBaseRegistry: load from DB failed ({}): {}", e.getMessage(), e.getMessage());
        }
    }

    /**
     * 返回该岗位可用的知识库名列表（岗位驱动下发用）。
     * roles 空=所有岗位可用；非空=仅 roles 含 role 的 KB。
     *
     * @param role 岗位。
     * @return 返回处理结果。
     */
    public List<String> listForRole(String role) {
        List<String> names = new ArrayList<>();
        for (KnowledgeBaseEntity kb : kbs.values()) {
            if (matchesRole(kb.getRoles(), role)) {
                names.add(kb.getName());
            }
        }
        return names;
    }

    /**
     * 全部 KB 快照（岗位管理页反向聚合用）。 
     *
     * @return 返回列表全部的结果。
     */
    public List<KnowledgeBaseEntity> listAll() {
        return new ArrayList<>(kbs.values());
    }

    /**
     * roles 含 role 或 roles 空=匹配（同 McpServiceConfig.isAvailableForRole）。 
     *
     * @param rolesJson 参数 rolesJson。
     * @param role 岗位。
     * @return 返回处理结果。
     */
    private boolean matchesRole(String rolesJson, String role) {
        if (rolesJson == null || rolesJson.isBlank() || "[]".equals(rolesJson.trim())) {
            return true;  // 空=共享
        }
        if (role == null) {
            return false;
        }
        try {
            @SuppressWarnings("unchecked")
            List<String> roles = MAPPER.readValue(rolesJson, List.class);
            return roles.contains(role);
        } catch (JsonProcessingException e) {
            log.warn("KB roles parse failed: {} - {}", rolesJson, e.getMessage());
            return false;
        }
    }
}
