/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.aml;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.mvp.runtime.edd.aml.AmlHitsResult;
import com.openjiuwen.mvp.runtime.edd.aml.AmlHitsClient;
import com.openjiuwen.lead.admin.agentbuilder.AgentDefinitionEntity;
import com.openjiuwen.lead.admin.agentbuilder.AgentDefinitionRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * EDD AML 规则筛查 REST 端点（PR③ Step C，展示层门控）。
 * 
 * <p>{@code GET /api/edd/aml-hits/{ticketNo}?agentId=...}：代理转发
 * {@link AmlHitsClient} 结果——接口原始 JSON + 获取时间 + 降级状态（方案 8.4-3）。
 * 门控与 {@code CitationController} 同款（Q19 复用 agent-def 查找）：
 * 编排页勾了 mcp-database 检索渠道（capabilities.traceability 含 db_field）才放行，
 * 否则 amlEnabled=false、result 为空。
 * 
 * <p>每次请求 forceRefresh 绕过 client 的 TTL 缓存（生成链路用缓存防连环超时；
 * 本端点是人工核对口径，要反映服务实时状态）。三态：HIT / NO_HIT / UNAVAILABLE
 * （未获取≠未命中，前端按 status 区分呈现）。
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/edd")
public class AmlHitsController {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final AgentDefinitionRepository agentDefRepo;

    public AmlHitsController(AgentDefinitionRepository agentDefRepo) {
        this.agentDefRepo = agentDefRepo;
    }

    /**
     * 取某工单的 AML 规则命中清单（db_field 门控，三态）。
     *
     * @param ticketNo 工单号（32 位 TSK_ID）
     * @param agentId  智能体 id（读其 agent-def 的 traceability 判断是否启用）
     * @return status=HIT/NO_HIT/UNAVAILABLE；result=契约 v1 原始 JSON（UNAVAILABLE 为 null）；
     *         text=三态统一文本化（与报告 6.24 栏位素材同源）；fetchedAt=本次获取时间。
     */
    @GetMapping("/aml-hits/{ticketNo}")
    public Map<String, Object> amlHits(
            @PathVariable String ticketNo,
            @RequestParam(required = false) String agentId) {
        List<String> traceabilityKeys = enabledTraceabilityKeys(agentId);
        boolean isEnabled = traceabilityKeys.contains("db_field");
        if (!isEnabled) {
            return Map.of(
                    "ticketNo", ticketNo,
                    "agentId", agentId == null ? "" : agentId,
                    "amlEnabled", false,
                    "traceabilityKeys", traceabilityKeys,
                    "status", "DISABLED",
                    "hitCount", 0,
                    "fetchedAt", now(),
                    "result", "",
                    "text", "未启用 AML 规则筛查（编排页未勾选 mcp-database / db_field）。",
                    "fetchError", "");
        }
        AmlHitsResult r = AmlHitsClient.getInstance().fetch(ticketNo, true);
        Map<String, Object> resp = new java.util.LinkedHashMap<>();
        resp.put("ticketNo", ticketNo);
        resp.put("agentId", agentId == null ? "" : agentId);
        resp.put("amlEnabled", true);
        resp.put("traceabilityKeys", traceabilityKeys);
        resp.put("status", r.status().name());
        resp.put("hitCount", r.hits().size());
        resp.put("generatedAt", r.generatedAt() == null ? "" : r.generatedAt());
        resp.put("fetchedAt", now());
        resp.put("result", parseContract(r.rawJson()).orElse(null));
        resp.put("text", r.textForReport());
        resp.put("fetchError", r.fetchError() == null ? "" : r.fetchError());
        return resp;
    }

    private static String now() {
        return LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    /**
     * 契约原始 JSON → JsonNode（UNAVAILABLE 时 rawJson 为 null → 返回 null）。 
     *
     * @param rawJson 原始JSON。
     * @return 返回处理结果。
     */
    private static Optional<JsonNode> parseContract(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(MAPPER.readTree(rawJson));
        } catch (JsonProcessingException e) {
            return Optional.of(MAPPER.createObjectNode().put("raw", rawJson));
        }
    }

    // ── 门控（仿 CitationController：精确 agentId 优先，agentId_ 前缀兜底）──

    /**
     * 读 agent-def 的 capabilities.traceability 全量 key(精确 agentId 优先,前缀兜底)。 
     *
     * @param agentId 智能体ID。
     * @return 返回处理结果。
     */
    private List<String> enabledTraceabilityKeys(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return List.of();
        }
        List<String> keys = agentDefRepo.findByAgentId(agentId)
                .map(AgentDefinitionEntity::getDefinitionJson)
                .map(this::traceabilityKeysOf)
                .orElse(List.of());
        if (!keys.isEmpty()) {
            return keys;
        }
        return agentDefRepo.findFirstByAgentIdStartingWithOrderByUpdatedAtDesc(agentId + "_")
                .map(AgentDefinitionEntity::getDefinitionJson)
                .map(this::traceabilityKeysOf)
                .orElse(List.of());
    }

    private List<String> traceabilityKeysOf(String definitionJson) {
        try {
            JsonNode root = MAPPER.readTree(definitionJson);
            JsonNode trace = root.path("capabilities").path("traceability");
            if (!trace.isArray()) {
                return List.of();
            }
            List<String> keys = new ArrayList<>();
            for (JsonNode t : trace) {
                String v = t.asText();
                if (v != null && !v.isBlank()) {
                    keys.add(v);
                }
            }
            return keys;
        } catch (JsonProcessingException ignored) {
            // definition_json 解析失败视为未启用(不阻断)
            return List.of();
        }
    }
}
