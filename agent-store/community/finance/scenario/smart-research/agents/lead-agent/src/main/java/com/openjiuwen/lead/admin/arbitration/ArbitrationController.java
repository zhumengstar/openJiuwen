/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.arbitration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.framework.eventlog.EventLog;
import com.openjiuwen.framework.eventlog.EventLogRecorder;
import com.openjiuwen.lead.admin.agentbuilder.AgentDefinitionEntity;
import com.openjiuwen.lead.admin.agentbuilder.AgentDefinitionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 多源仲裁读回端点（SDK能力清单 §⑧ multi_arbiter）。
 * 
 * <p>返回某会话的仲裁规则解析（手解 definition_json capabilities.arbitration，口径与运行时
 * standalone-mvp {@code ArbitrationRules.from} 一致：策略取首命中、排序取首命中、缺省
 * mark_conflict/timestamp——存量 ["timestamp"] 解析为启用+默认策略）+ ARBITRATION_CONFLICT
 * 冲突事件列表（event_log 账本，运行时 MultiSourceArbiter.recordConflict 落库）。
 * 
 * <p>门控定位口径同 RatingController：agentId 必填；前缀兜底仅用于定位归属 agent 记录，
 * 门控值严格取定位记录 definition_json（防跨记录把显式未勾翻成已勾）。
 * 
 * <p>{@code enabled} = 仲裁规则已配置（capabilities.arbitration 非空且含已知 token）；
 * 未启用时运行时仍做冲突检测并写事件（resolution=un_arbitrated 降级语义），端点照常返回冲突。
 * 
 * <p><b>已知局限（文档化）</b>：冲突检测锚定 docId（DB=栏位稳定 ID / KB、WEB=内容哈希）——
 * 「DB 与 WEB 对同一指标给出不同值」两 docId 不同，当前检测不出；本端点冲突列表不含此类
 * 跨源同指标冲突，未来语义 docId（指标级实体对齐）时扩展。
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/arbitration")
public class ArbitrationController {
    private static final Logger log = LoggerFactory.getLogger(ArbitrationController.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 权威等级固定不可配（与运行时 MultiSourceArbiter.authorityOf 同序：高→低）。 */
    private static final List<String> AUTHORITY_ORDER =
            List.of("用户输入", "数据库", "知识库", "接口/API", "联网搜索");

    private static final List<String> STRATEGY_TOKENS =
            List.of("mark_conflict", "prefer_authority", "llm_adjudicate");
    private static final List<String> SORT_TOKENS = List.of("timestamp", "credibility");

    private final AgentDefinitionRepository agentDefRepo;

    public ArbitrationController(AgentDefinitionRepository agentDefRepo) {
        this.agentDefRepo = agentDefRepo;
    }

    /**
     * 取某会话的仲裁规则 + 冲突事件。
     *
     * @param sessionId 会话 id（前端 thread.id = lead conversationId）
     * @param agentId   智能体 id（必填，定位 def 解析 capabilities.arbitration）
     * @return {sessionId, agentId, enabled, strategy, sortBy, authorityOrder, conflicts}
     */
    @GetMapping("/sessions/{sessionId}")
    public Map<String, Object> session(
            @PathVariable String sessionId,
            @RequestParam String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return Map.of("error", "agentId 必填");
        }
        AgentDefinitionEntity entity = locateAgent(agentId).orElse(null);
        List<String> rules = arbitrationRulesOf(entity);
        boolean isEnabled = !rules.isEmpty();

        boolean isStorageConfigured = EventLogRecorder.isConfigured();
        List<EventLog> conflicts = isStorageConfigured
                ? EventLogRecorder.readBySessionAndType(sessionId, EventLog.TYPE_ARBITRATION_CONFLICT)
                : List.of();

        Map<String, Object> body = new HashMap<>();
        body.put("sessionId", sessionId);
        body.put("agentId", agentId);
        body.put("enabled", isEnabled);
        body.put("strategy", firstToken(rules, STRATEGY_TOKENS).orElse(null));
        body.put("sortBy", firstToken(rules, SORT_TOKENS).orElse(null));
        body.put("authorityOrder", AUTHORITY_ORDER);
        body.put("conflicts", conflicts);
        return body;
    }

    /**
     * 定位归属 agent 记录（口径同 RatingController.locateAgent：精确 agentId+published 优先，
     * 精确无记录才 {@code agentId_} 前缀取最新 published 兜底；LIKE 通配注入防护；
     * 异常一律 null 不 500）。
     *
     * @param agentId 智能体ID。
     * @return 返回处理结果。
     */
    private Optional<AgentDefinitionEntity> locateAgent(String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return Optional.empty();
        }
        try {
            AgentDefinitionEntity exact = agentDefRepo
                    .findFirstByAgentIdAndStatusOrderByUpdatedAtDesc(agentId, "published").orElse(null);
            if (exact != null) {
                return Optional.of(exact);
            }
            if (agentId.indexOf('%') >= 0) {
                return Optional.empty();
            }
            return agentDefRepo
                    .findFirstByAgentIdStartingWithAndStatusOrderByUpdatedAtDesc(agentId + "_", "published");
        } catch (DataAccessException e) {
            log.warn("[arbitration] failed to locate agent record [{}]: {}",
                    agentId, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /**
     * 手解 definition_json capabilities.arbitration（token 白名单过滤；解析失败/无 def=空规则）。 
     *
     * @param entity 实体。
     * @return 返回处理结果。
     */
    private List<String> arbitrationRulesOf(AgentDefinitionEntity entity) {
        if (entity == null || entity.getDefinitionJson() == null) {
            return List.of();
        }
        try {
            JsonNode arr = MAPPER.readTree(entity.getDefinitionJson())
                    .path("capabilities").path("arbitration");
            if (!arr.isArray()) {
                return List.of();
            }
            List<String> tokens = new ArrayList<>();
            for (JsonNode n : arr) {
                String t = n.asText("");
                if (STRATEGY_TOKENS.contains(t) || SORT_TOKENS.contains(t)) {
                    tokens.add(t);
                }
            }
            return tokens;
        } catch (JsonProcessingException ignored) {
            return List.of();   // definition_json 解析失败视为未启用（不阻断）
        }
    }

    /**
     * 取首命中 token（启用了但无此类 token 返回 null——前端按 enabled 兜底展示缺省值）。 
     *
     * @param rules 规则列表。
     * @param tokens 参数 tokens。
     * @return 返回处理结果。
     */
    private Optional<String> firstToken(List<String> rules, List<String> tokens) {
        for (String t : tokens) {
            if (rules.contains(t)) {
                return Optional.of(t);
            }
        }
        return Optional.empty();
    }
}
