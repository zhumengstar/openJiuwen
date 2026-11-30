/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.outline;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.openjiuwen.mvp.runtime.structure.OutlineNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * P-1 大纲闸门 REST 控制器（通用方案 §3 双入口的 REST 侧——面板按钮直达）。
 * 
 * <p>端点（与对话 confirm 工具等价汇聚 {@link OutlineService}）：
 * <ul>
 *   <li>GET  /api/admin/outline/{sessionId} — 取大纲实例（draft 草案 / frozen 冻结）</li>
 *   <li>PUT  /api/admin/outline/{sessionId}/edit — 编辑 L2（实时校验，返回冲突）</li>
 *   <li>POST /api/admin/outline/{sessionId}/confirm — 确认冻结 L3（解锁编排器）</li>
 * </ul>
 * 
 * <p>鉴权同 AgentBuilderController（管理面 JWT）。confirmedBy 从请求体或 JWT 取。
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/admin/outline")
public class OutlineController {
    private static final Logger log = LoggerFactory.getLogger(OutlineController.class);

    private final OutlineService service;

    public OutlineController(OutlineService service) {
        this.service = service;
    }

    /**
     * 取会话的大纲实例（草案/冻结） 
     *
     * @param sessionId 会话ID。
     * @return 返回获取的结果。
     */
    @GetMapping("/{sessionId}")
    public ResponseEntity<Map<String, Object>> get(@PathVariable String sessionId) {
        Optional<OutlineInstanceEntity> entity = service.get(sessionId);
        if (entity.isEmpty()) {
            return ResponseEntity.ok(Map.of("status", "none", "message", "未生成大纲（outline_gate=off 或未启动报告）"));
        }
        OutlineInstanceEntity e = entity.get();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessionId", sessionId);
        result.put("status", e.getStatus());
        result.put("version", e.getVersion());
        result.put("l2Outline", e.getL2OutlineJson());
        result.put("l3Frozen", e.getL3FrozenJson());
        result.put("conflicts", e.getConflictsJson());
        return ResponseEntity.ok(result);
    }

    /**
     * 编辑 L2 大纲（实时校验）。body: {nodes: [...], workflowDeps: {nodeId: [deps]}} 
     *
     * @param sessionId 会话ID。
     * @param body 请求体。
     * @return 返回处理结果。
     */
    @PutMapping("/{sessionId}/edit")
    public ResponseEntity<Map<String, Object>> edit(@PathVariable String sessionId,
            @RequestBody Map<String, Object> body) {
        try {
            List<OutlineNode> nodes = parseNodes(body.get("nodes"));
            Map<String, List<String>> deps = parseDeps(body.get("workflowDeps"));
            OutlineInstanceEntity e = service.editOutline(sessionId, nodes, deps);
            return ResponseEntity.ok(Map.of(
                "status", e.getStatus(),
                "l2Outline", e.getL2OutlineJson(),
                "conflicts", e.getConflictsJson() == null ? "[]" : e.getConflictsJson()));
        } catch (IllegalStateException | IllegalArgumentException
                | org.springframework.dao.DataAccessException ex) {
            // 边界兜底：编辑流程（入参解析 + 服务层落库混合），异常族未知
            log.warn("edit outline failed session={}: {}", sessionId, ex.getMessage());
            return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
        }
    }

    /**
     * 确认冻结 L3。body: {nodes: [...], workflowDeps: {...}, confirmedBy: "..."} 
     *
     * @param sessionId 会话ID。
     * @param body 请求体。
     * @return 返回处理结果。
     */
    @PostMapping("/{sessionId}/confirm")
    public ResponseEntity<Map<String, Object>> confirm(@PathVariable String sessionId,
            @RequestBody Map<String, Object> body) {
        try {
            List<OutlineNode> nodes = parseNodes(body.get("nodes"));
            Map<String, List<String>> deps = parseDeps(body.get("workflowDeps"));
            Object confirmedByRaw = body.getOrDefault("confirmedBy", "user");
            String confirmedBy = confirmedByRaw instanceof String s ? s : "user";
            OutlineInstanceEntity e = service.confirmOutline(sessionId, nodes, deps, confirmedBy);
            // 确认成功→解锁编排器（start_report 闸门挂起时已 register 但未 start，此处补 start）
            if ("frozen".equals(e.getStatus())) {
                java.util.Optional<com.openjiuwen.mvp.runtime.orchestration.ReportOrchestrator> orch =
                    com.openjiuwen.mvp.runtime.orchestration.OrchestratorRegistry.get(sessionId);
                if (orch.isPresent()) {
                    orch.get().start();
                    log.info("P-1 outline confirmed, unlock orchestrator to start writing: session={}", sessionId);
                } else {
                    log.warn("P-1 outline confirmed but no pending orchestrator (start_report may not have triggered "
                            + "or already timed out): session={}", sessionId);
                }
            }
            return ResponseEntity.ok(Map.of(
                "status", e.getStatus(),
                "l3Frozen", e.getL3FrozenJson(),
                "message", "大纲已冻结，开始取材写作"));
        } catch (IllegalStateException | IllegalArgumentException
                | org.springframework.dao.DataAccessException ex) {
            // 边界兜底：确认流程（入参解析 + 服务层冻结 + 编排器解锁混合），异常族未知
            log.warn("confirm outline failed session={}: {}", sessionId, ex.getMessage());
            return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage()));
        }
    }

    private List<OutlineNode> parseNodes(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<OutlineNode> nodes = new ArrayList<>();
        for (Object item : list) {
            addNode(nodes, item);
        }
        return nodes;
    }

    /**
     * 解析单个节点项（Map 直接转换，String 按 JSON 数组解析）。
     *
     * @param nodes 收集容器。
     * @param item 单项。
     */
    @SuppressWarnings("unchecked")
    private void addNode(List<OutlineNode> nodes, Object item) {
        if (item instanceof Map<?, ?> m) {
            nodes.add(nodeFromMap((Map<String, Object>) m));
            return;
        }
        if (!(item instanceof String s)) {
            return;
        }
        // 前端可能传 JSON 字符串
        try {
            List<Map<String, Object>> parsed = new com.fasterxml.jackson.databind.ObjectMapper()
                .readValue(s, new com.fasterxml.jackson.core.type.TypeReference<>() {});
            for (Map<String, Object> m : parsed) {
                nodes.add(nodeFromMap(m));
            }
        } catch (JsonProcessingException ignored) {
            // 单条脏数据跳过，不影响其余节点
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, List<String>> parseDeps(Object raw) {
        if (!(raw instanceof Map<?, ?> m)) {
            return Map.of();
        }
        Map<String, List<String>> deps = new LinkedHashMap<>();
        for (var e : m.entrySet()) {
            if (e.getValue() instanceof List<?> l) {
                List<String> ds = new ArrayList<>();
                for (Object o : l) {
                    ds.add(String.valueOf(o));
                }
                deps.put(String.valueOf(e.getKey()), ds);
            }
        }
        return deps;
    }

    /**
     * 请求体条目 → 节点。**委托 {@link OutlineNode#fromJson}**（全仓唯一反序列化实现）——
     * 此前这里是一份手写解析、不读 {@code children}，编辑/确认提交会把小节**静默丢掉**
     * （前端看得见、提交后被吞，硬门②）。
     *
     * @param m 参数 m。
     * @return 返回节点源映射的结果。
     */
    private OutlineNode nodeFromMap(Map<String, Object> m) {
        return OutlineNode.fromJson(m);
    }
}
