/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.agentbuilder;

import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Agent 模板管理 API（已发布框架构建子智能体的导入/导出/标记/列表/删除）。
 * 
 * <p>端点：
 * <ul>
 *   <li>GET    /api/admin/agent-templates            — 列模板（创建向导画廊 + 管理）</li>
 *   <li>GET    /api/admin/agent-templates/{id}        — 获取单个模板详情</li>
 *   <li>POST   /api/admin/agent-templates/mark       — 标记已发布定义为模板（upsert 仅取最新）</li>
 *   <li>GET    /api/admin/agent-templates/{id}/export — 下载模板文件（wrapper JSON）</li>
 *   <li>POST   /api/admin/agent-templates/import     — 上传导入模板</li>
 *   <li>DELETE /api/admin/agent-templates/{id}       — 删除模板（不动源智能体）</li>
 * </ul>
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/admin/agent-templates")
public class AgentTemplateController {
    private final AgentTemplateService service;

    public AgentTemplateController(AgentTemplateService service) {
        this.service = service;
    }

    /**
     * 列表。
     *
     * @return 返回列表的结果。
     */
    @GetMapping
    public List<Map<String, Object>> list() {
        return service.listAll();
    }

    /**
     * 获取。
     *
     * @param id ID。
     * @return 返回获取的结果。
     */
    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable String id) {
        try {
            return ResponseEntity.ok(service.detail(id));
        } catch (NoSuchElementException e) {
            // 边界兜底：模板 id 不存在，统一映射为 HTTP 404
            return ResponseEntity.notFound().build();
        }
    }

    /**
     * 标记。
     *
     * @param req 请求。
     * @return 返回标记的结果。
     */
    @PostMapping("/mark")
    public ResponseEntity<Map<String, Object>> mark(@RequestBody Map<String, String> req) {
        String definitionId = req.get("definitionId");
        if (definitionId == null || definitionId.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "definitionId is required"));
        }
        try {
            return ResponseEntity.ok(service.mark(definitionId));
        } catch (NoSuchElementException | IllegalStateException
                 | IllegalArgumentException | DataAccessException e) {
            // 边界兜底：id 不存在 / 状态不满足 / 定义无法解析 / 落库失败，统一映射为 HTTP 500
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * 导出。
     *
     * @param id ID。
     * @return 返回导出的结果。
     */
    @GetMapping("/{id}/export")
    public ResponseEntity<byte[]> export(@PathVariable String id) {
        try {
            AgentTemplateEntity tpl = service.get(id);
            String json = service.exportJson(tpl);
            String filename = sanitizeFileName(tpl.getTemplateName()) + ".agent-template.json";
            return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION,
                    "attachment; filename*=UTF-8''" + URLEncoder.encode(filename, StandardCharsets.UTF_8))
                .contentType(MediaType.APPLICATION_JSON)
                .body(json.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchElementException | IllegalStateException | DataAccessException e) {
            // 边界兜底：id 不存在 / 序列化失败 / 查询失败，统一映射为 HTTP 500
            return ResponseEntity.internalServerError().build();
        }
    }

    /**
     * 导入模板。
     *
     * @param file 文件。
     * @return 返回导入模板的结果。
     */
    @PostMapping("/import")
    public ResponseEntity<Map<String, Object>> importTemplate(@RequestParam("file") MultipartFile file) {
        try {
            return ResponseEntity.ok(service.importTemplate(file));
        } catch (IllegalArgumentException | IllegalStateException | DataAccessException e) {
            // 边界兜底：上传内容/结构校验失败 + 落库失败，统一映射为 HTTP 400
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        }
    }

    /**
     * 删除。
     *
     * @param id ID。
     * @return 返回删除的结果。
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> delete(@PathVariable String id) {
        try {
            service.delete(id);
            return ResponseEntity.ok(Map.of("ok", true));
        } catch (NoSuchElementException | DataAccessException e) {
            // 边界兜底：id 不存在 / 删除落库失败，统一映射为 HTTP 500
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    private String sanitizeFileName(String name) {
        if (name == null || name.isBlank()) {
            return "agent-template";
        }
        String s = name.replaceAll("[\\\\/:*?\"<>|\\s]+", "-").trim();
        return s.isEmpty() ? "agent-template" : s;
    }
}
