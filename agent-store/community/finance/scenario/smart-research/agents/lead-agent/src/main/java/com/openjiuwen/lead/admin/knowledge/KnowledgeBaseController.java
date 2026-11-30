/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.knowledge;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 知识库管理 Controller（岗位管理/C13）。/admin/knowledge-bases CRUD。
 * 
 * <p>知识库元数据 + ragConnectionId（关联 RAG 接入配置）+ externalKbId。
 * RAG 连接信息（provider/apiBase/apiKey）由 rag_connection 管理（见 RagConnectionController）。
 * 检索/入库走 KnowledgeRetrieveController 代理。
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/admin/knowledge-bases")
public class KnowledgeBaseController {
    private static final Logger log = LoggerFactory.getLogger(KnowledgeBaseController.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final KnowledgeBaseRepository repo;
    private final KnowledgeBaseRegistry registry;

    public KnowledgeBaseController(KnowledgeBaseRepository repo, KnowledgeBaseRegistry registry) {
        this.repo = repo;
        this.registry = registry;
    }

    /**
     * 列表。 
     *
     * @return 返回列表的结果。
     */
    @GetMapping
    public List<Map<String, Object>> list() {
        return repo.findAll().stream().map(this::toView).toList();
    }

    /**
     * 新增（按 id upsert）。 
     *
     * @param body 请求体。
     * @return 返回创建的结果。
     */
    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        KnowledgeBaseEntity entity = fromBody(body, new KnowledgeBaseEntity());
        if (entity.getId() == null || entity.getId().isBlank()) {
            entity.setId("kb_" + Long.toString(System.currentTimeMillis(), 36));
        }
        if (entity.getStoreType() == null) {
            entity.setStoreType("in_memory");
        }
        if (entity.getStatus() == null) {
            entity.setStatus("active");
        }
        repo.save(entity);
        registry.reloadFromDb();
        log.info("KnowledgeBase created: {} ({})", entity.getId(), entity.getName());
        return toView(entity);
    }

    /**
     * 更新。 
     *
     * @param id ID。
     * @param body 请求体。
     * @return 返回更新的结果。
     */
    @PutMapping("/{id}")
    public Map<String, Object> update(@PathVariable String id, @RequestBody Map<String, Object> body) {
        KnowledgeBaseEntity entity = repo.findById(id).orElseThrow();
        fromBody(body, entity);
        repo.save(entity);
        registry.reloadFromDb();
        return toView(entity);
    }

    /**
     * 删除。 
     *
     * @param id ID。
     * @return 返回删除的结果。
     */
    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        repo.deleteById(id);
        registry.reloadFromDb();
        log.info("KnowledgeBase deleted: {}", id);
        return Map.of("ok", true);
    }

    private KnowledgeBaseEntity fromBody(Map<String, Object> body, KnowledgeBaseEntity entity) {
        if (body.get("id") != null) {
            entity.setId(String.valueOf(body.get("id")));
        }
        if (body.get("name") != null) {
            entity.setName(String.valueOf(body.get("name")));
        }
        if (body.get("storeType") != null) {
            entity.setStoreType(String.valueOf(body.get("storeType")));
        }
        if (body.get("docCount") instanceof Number docCount) {
            entity.setDocCount(docCount.intValue());
        }
        if (body.get("description") != null) {
            entity.setDescription(String.valueOf(body.get("description")));
        }
        if (body.get("status") != null) {
            entity.setStatus(String.valueOf(body.get("status")));
        }
        if (body.containsKey("ragConnectionId")) {
            Object v = body.get("ragConnectionId");
            entity.setRagConnectionId(v == null ? null : String.valueOf(v));
        }
        if (body.get("externalKbId") != null) {
            entity.setExternalKbId(String.valueOf(body.get("externalKbId")));
        }
        // roles：对象→JSON 字符串，字符串原样
        if (body.get("roles") != null) {
            entity.setRoles(body.get("roles") instanceof String ? (String) body.get("roles") : toJson(body.get(
                    "roles")).orElse(null));
        }
        return entity;
    }

    private Map<String, Object> toView(KnowledgeBaseEntity e) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", e.getId());
        v.put("name", e.getName());
        v.put("storeType", e.getStoreType());
        v.put("docCount", e.getDocCount());
        v.put("roles", e.getRoles());
        v.put("ragConnectionId", e.getRagConnectionId());
        v.put("externalKbId", e.getExternalKbId());
        v.put("status", e.getStatus());
        v.put("description", e.getDescription());
        return v;
    }

    private Optional<String> toJson(Object obj) {
        try {
            return Optional.of(MAPPER.writeValueAsString(obj));
        } catch (JsonProcessingException e) {
            // 边界兜底：roles 序列化失败，按无 roles 处理
            return Optional.empty();
        }
    }
}
