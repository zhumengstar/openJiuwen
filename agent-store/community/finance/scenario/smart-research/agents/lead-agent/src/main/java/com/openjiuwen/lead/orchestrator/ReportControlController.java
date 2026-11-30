/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import com.openjiuwen.lead.security.SessionOwnershipGuard;
import com.openjiuwen.mvp.runtime.material.MaterialNeed;
import com.openjiuwen.mvp.runtime.orchestration.OrchestratorControl.ControlResult;
import com.openjiuwen.mvp.runtime.orchestration.OrchestratorControl.MaterialReceipt;
import com.openjiuwen.mvp.runtime.orchestration.OrchestratorControl.PlanPatch;
import com.openjiuwen.mvp.runtime.orchestration.OrchestratorRegistry;
import com.openjiuwen.mvp.runtime.orchestration.OrchestratorStatus.NodeStatus;
import com.openjiuwen.mvp.runtime.orchestration.ReportOrchestrator;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 报告编排器控制面 REST 端点（P3 顺序2 双入口的 UI 直达侧）。
 *
 * <p>设计锚点：通用方案 §12.6-① 双入口汇聚——本端点与 DeepAgent 控制动词工具
 * （对话路径，P3-4 接线）经 {@link OrchestratorRegistry} 拿同一个编排器实例，
 * 控制状态只有一份。UI 暂停/停止按钮直调本端点：省一轮 LLM 往返、不被对话层故障连坐。
 *
 * <p>鉴权：/api/**
 * 走全局 JwtAuthFilter（与其他端点同约定）+ 会话属主越权守卫（PR-3/3，
 * {@link SessionOwnershipGuard}）：path 里他人 sessionId → 404（不泄露存在性），admin 旁路。
 * 
 * <p>编排器实例由 P3-4 接线（start_report）注册——接线前所有端点返回 404
 * （该会话未走编排器链路），不影响现有 DeepAgent 链路。
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/report/{sessionId}/control")
public class ReportControlController {
    private final com.openjiuwen.lead.admin.eta.EtaService etaService;

    /** 会话属主越权守卫（PR-3/3，IDOR/BOLA）：控制面 9 端点全部先验属主再验编排器实例。 */
    private final SessionOwnershipGuard ownershipGuard;

    public ReportControlController(com.openjiuwen.lead.admin.eta.EtaService etaService,
                                   SessionOwnershipGuard ownershipGuard) {
        this.etaService = etaService;
        this.ownershipGuard = ownershipGuard;
    }

    /**
     * 无实例时的统一 404（接线前/会话未走编排器链路/已清理/服务重启丢失）。 
     *
     * @param sessionId 会话ID。
     * @return 返回处理结果。
     */
    private static ReportOrchestrator require(String sessionId) {
        return OrchestratorRegistry.get(sessionId).orElseThrow(() ->
            new ResponseStatusException(HttpStatus.NOT_FOUND,
                "该会话无编排器实例（未走编排器链路、报告已结束或服务已重启）: " + sessionId
                    + "。报告已结束时请在对话框直接说\"扩大搜索\"，由写作智能体处理"));
    }

    /**
     * 暂停：不再派发新章，进行中的章写完即停（§12.6-① 协作式）。 
     *
     * @param sessionId 会话ID。
     * @param httpRequest HTTP请求。
     * @return 返回处理结果。
     */
    @PostMapping("/pause")
    public ResponseEntity<Map<String, Object>> pause(@PathVariable String sessionId, HttpServletRequest httpRequest) {
        ownershipGuard.requireOwner(httpRequest, sessionId);  // 越权守卫（PR-3）：他人会话→404
        return ResponseEntity.ok(toMap(require(sessionId).pause()));
    }

    /**
     * 恢复：暂停点续跑，已完成内容零重算。 
     *
     * @param sessionId 会话ID。
     * @param httpRequest HTTP请求。
     * @return 返回处理结果。
     */
    @PostMapping("/resume")
    public ResponseEntity<Map<String, Object>> resume(@PathVariable String sessionId, HttpServletRequest httpRequest) {
        ownershipGuard.requireOwner(httpRequest, sessionId);  // 越权守卫（PR-3）
        return ResponseEntity.ok(toMap(require(sessionId).resume()));
    }

    /**
     * 终止：未启动章不再派发，已完成内容保留；续写=新 start_report。body: {reason}。 
     *
     * @param sessionId 会话ID。
     * @param body 请求体。
     * @param httpRequest HTTP请求。
     * @return 返回取消的结果。
     */
    @PostMapping("/cancel")
    public ResponseEntity<Map<String, Object>> cancel(@PathVariable String sessionId,
            @RequestBody(required = false) Map<String, Object> body, HttpServletRequest httpRequest) {
        ownershipGuard.requireOwner(httpRequest, sessionId);  // 越权守卫（PR-3）：终止他人报告=最重破坏面
        String reason = body == null ? null : String.valueOf(body.getOrDefault("reason", ""));
        return ResponseEntity.ok(toMap(require(sessionId).cancel(reason)));
    }

    /**
     * 块级跳过（降级为模板占位）。body: {nodeId, blockId}。 
     *
     * @param sessionId 会话ID。
     * @param body 请求体。
     * @param httpRequest HTTP请求。
     * @return 返回处理结果。
     */
    @PostMapping("/skip-block")
    public ResponseEntity<Map<String, Object>> skipBlock(@PathVariable String sessionId,
            @RequestBody Map<String, Object> body, HttpServletRequest httpRequest) {
        ownershipGuard.requireOwner(httpRequest, sessionId);  // 越权守卫（PR-3）
        String nodeId = str(body, "nodeId").orElse(null);
        String blockId = str(body, "blockId").orElse(null);
        return ResponseEntity.ok(toMap(require(sessionId).skipBlock(nodeId, blockId)));
    }

    /**
     * 修正取材计划（仅取材期受理，写作期返回 rewrite 替代路径）。
     *  body: {nodeId, addNeeds: [{sectionId, need, keywords}], removeSectionIds: []}。 
     *
     * @param sessionId 会话ID。
     * @param body 请求体。
     * @param httpRequest HTTP请求。
     * @return 返回处理结果。
     */
    @PostMapping("/modify-plan")
    public ResponseEntity<Map<String, Object>> modifyPlan(@PathVariable String sessionId,
            @RequestBody Map<String, Object> body, HttpServletRequest httpRequest) {
        ownershipGuard.requireOwner(httpRequest, sessionId);  // 越权守卫（PR-3）
        String nodeId = str(body, "nodeId").orElse(null);
        try {
            PlanPatch patch = parsePatch(body);
            return ResponseEntity.ok(toMap(require(sessionId).modifyMaterialPlan(nodeId, patch)));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    /**
     * 用户材料注入（Pack 已建立即生效）。body: {nodeId, sectionId, content, confirmedBy}。 
     *
     * @param sessionId 会话ID。
     * @param body 请求体。
     * @param httpRequest HTTP请求。
     * @return 返回处理结果。
     */
    @PostMapping("/inject-material")
    public ResponseEntity<Map<String, Object>> injectMaterial(@PathVariable String sessionId,
            @RequestBody Map<String, Object> body, HttpServletRequest httpRequest) {
        ownershipGuard.requireOwner(httpRequest, sessionId);  // 越权守卫（PR-3）：往他人报告注材料=污染正文
        String nodeId = str(body, "nodeId").orElse(null);
        String sectionId = str(body, "sectionId").orElse(null);
        String content = str(body, "content").orElse(null);
        String confirmedBy = str(body, "confirmedBy").orElse(null);
        try {
            MaterialReceipt receipt = require(sessionId)
                .injectMaterial(nodeId, sectionId, content, confirmedBy);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("nodeId", receipt.nodeId());
            out.put("sectionId", receipt.sectionId());
            out.put("status", receipt.status());
            out.put("message", receipt.message());
            return ResponseEntity.ok(out);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    /**
     * 扩搜（W1.5 检索计划卡「扩大搜索」直达，对话 expand_search 双入口同源）：
     *  body: {chapter: 3, topics: ["更多厂商市场份额具体数据"]}。
     *  取材前→并入本章取材计划；已取材→预算受理（每章≤2次/单次≤3主题/每节≤1次）后
     *  自动单章重取重写（报告进行中则章末队列，完成后自动执行）。 
     *
     * @param sessionId 会话ID。
     * @param body 请求体。
     * @param httpRequest HTTP请求。
     * @return 返回处理结果。
     */
    @PostMapping("/expand-search")
    public ResponseEntity<Map<String, Object>> expandSearch(@PathVariable String sessionId,
            @RequestBody Map<String, Object> body, HttpServletRequest httpRequest) {
        ownershipGuard.requireOwner(httpRequest, sessionId);  // 越权守卫（PR-3）
        int chapter;
        try {
            chapter = Integer.parseInt(String.valueOf(body.get("chapter")).replaceAll("[^0-9]", ""));
        } catch (NumberFormatException e) {
            // 边界兜底：chapter 字段解析（空/非数字）抛 NumberFormatException
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "chapter 必填（阿拉伯章号数字）");
        }
        if (chapter <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "chapter 必填（阿拉伯章号数字）");
        }
        List<String> topics = new ArrayList<>();
        if (body.get("topics") instanceof List<?> ts) {
            for (Object t : ts) {
                if (t != null && !String.valueOf(t).isBlank()) {
                    topics.add(String.valueOf(t).trim());
                }
            }
        }
        if (topics.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "topics 必填（要追加的检索主题，每项一个）");
        }
        List<MaterialNeed> addNeeds = new ArrayList<>();
        for (int i = 0; i < topics.size(); i++) {
            // 扩搜主题本身就是该"虚拟节"的唯一必须覆盖要点（同 StartReportTool.expandPatch）
            addNeeds.add(new MaterialNeed("expansion." + (i + 1), topics.get(i), List.of(), null,
                List.of(topics.get(i))));
        }
        return ResponseEntity.ok(toMap(require(sessionId)
            .expandSearch(chapter, new PlanPatch(addNeeds, List.of()))));
    }

    /**
     * 全景状态：控制态+各章状态+进度+失败清单（get_status 单一真值源，§12.6-①）。 
     *
     * @param sessionId 会话ID。
     * @param httpRequest HTTP请求。
     * @return 返回状态的结果。
     */
    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status(@PathVariable String sessionId, HttpServletRequest httpRequest) {
        ownershipGuard.requireOwner(httpRequest, sessionId);  // 越权守卫（PR-3）：他人报告进度也是情报
        ReportOrchestrator orchestrator = require(sessionId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sessionId", sessionId);
        out.put("controlState", orchestrator.status().controlState().name());
        out.put("progress", orchestrator.status().progressText());
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (Map.Entry<String, NodeStatus> e : orchestrator.status().snapshot().entrySet()) {
            NodeStatus s = e.getValue();
            Map<String, Object> n = new LinkedHashMap<>();
            n.put("nodeId", s.nodeId());
            n.put("type", s.type());
            n.put("skill", s.skill());
            n.put("state", s.state().name());
            n.put("phase", s.phase() == null ? null : s.phase().name());
            n.put("summary", s.summary());
            n.put("skippedBlocks", List.copyOf(orchestrator.status().skippedBlocksOf(s.nodeId())));
            nodes.add(n);
        }
        out.put("nodes", nodes);
        out.put("failedCount", orchestrator.status().failedNodes().size());
        return ResponseEntity.ok(out);
    }

    /**
     * ETA 估算（§10.5 有数可期）：基于编排器进度 + 历史中位数估算章剩余/报告剩余。
     *  无编排器/已终态→404。首次运行无历史用规则估算。 
     *
     * @param sessionId 会话ID。
     * @param httpRequest HTTP请求。
     * @return 返回处理结果。
     */
    @GetMapping("/eta")
    public ResponseEntity<Map<String, Object>> eta(@PathVariable String sessionId, HttpServletRequest httpRequest) {
        ownershipGuard.requireOwner(httpRequest, sessionId);  // 越权守卫（PR-3）
        require(sessionId);  // 404 无编排器
        Map<String, Object> eta = etaService.estimate(sessionId);
        if (eta.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND,
                "报告已结束，无 ETA: " + sessionId);
        }
        return ResponseEntity.ok(eta);
    }

    // ---- 转换辅助 ----

    private static Map<String, Object> toMap(ControlResult result) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("accepted", result.accepted());
        out.put("controlState", result.controlState());
        out.put("message", result.message());
        return out;
    }

    @SuppressWarnings("unchecked")
    private static PlanPatch parsePatch(Map<String, Object> body) {
        List<MaterialNeed> addNeeds = new ArrayList<>();
        Object rawNeeds = body.get("addNeeds");
        if (rawNeeds instanceof List<?> needs) {
            for (Object item : needs) {
                if (!(item instanceof Map)) {
                    continue;
                }
                Map<String, Object> m = (Map<String, Object>) item;
                addNeeds.add(new MaterialNeed(
                    str(m, "sectionId").orElse(null), str(m, "need").orElse(null),
                    m.get("keywords") instanceof List<?> k
                        ? k.stream().map(String::valueOf).toList() : List.of(),
                    m.get("preferredSource") == null ? null : String.valueOf(m.get("preferredSource"))));
            }
        }
        List<String> removeSectionIds = new ArrayList<>();
        Object rawRemove = body.get("removeSectionIds");
        if (rawRemove instanceof List<?> remove) {
            remove.forEach(r -> removeSectionIds.add(String.valueOf(r)));
        }
        return new PlanPatch(addNeeds, removeSectionIds);
    }

    private static Optional<String> str(Map<String, Object> body, String key) {
        Object v = body == null ? null : body.get(key);
        return v == null ? Optional.empty() : Optional.of(String.valueOf(v));
    }
}
