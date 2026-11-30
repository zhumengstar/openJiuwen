/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.rating;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.framework.rating.RatingEvent;
import com.openjiuwen.framework.rating.RatingEventRecorder;
import com.openjiuwen.framework.rating.RatingResult;
import com.openjiuwen.lead.admin.agentbuilder.AgentDefinitionEntity;
import com.openjiuwen.lead.admin.agentbuilder.AgentDefinitionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * rating 评分读回端点（展示层门控，照 CitationController 结构）。
 * 
 * <p>按会话读评分能力状态 + 最新评分结果 + 全量评分事件（rating_event 表，L2
 * {@link RatingEventRecorder} 落库/读回）。与触发端 CheckReportRatingTool 共用同一门控键
 * capabilities.rating（SDK能力清单 §五：勾选=评分能力可用开关）。
 * 
 * <p><b>门控口径（F8）</b>：capabilities.rating <b>手解 raw definition_json</b>（不走
 * AgentDefinition 反序列化，防模型字段没回读到）；查 agent 记录精确 agentId 优先、精确无记录
 * 才用 {@code agentId_} 前缀兜底——但前缀兜底仅用于<b>定位归属 agent 记录</b>，门控值严格取
 * 「定位到的那条记录」的 definition_json（不跨记录合并、不因前缀命中旧实例把显式未勾翻成已勾——
 * 用户端 thread.agent_type 存基础 id，编排页保存能力勾选落在注册实例 id（基础id_时间戳）上，
 * 与 CitationController 同源理由）。
 * 
 * <p>⚠ <b>agentId 必填</b>（有意偏离 CitationController 的 required=false，防无主查询返回
 * 一整个会话的评分数据；缺参/空白返回 400）。
 * 
 * <p>⚠ 持久化前提：lead 进程必须导出平台库配置（REPORT_DB_* 或旧名 EDD_DB_*，同 runtime_citation）才落 rating_event；
 * 未配置 → events 空、result 空占位，不 500（评分功能本身不受影响）。
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/rating")
public class RatingController {
    private static final Logger log = LoggerFactory.getLogger(RatingController.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final AgentDefinitionRepository agentDefRepo;

    public RatingController(AgentDefinitionRepository agentDefRepo) {
        this.agentDefRepo = agentDefRepo;
    }

    /**
     * 取某会话的评分状态 + 最新结果 + 全量事件。
     *
     * @param sessionId 会话 id（前端 thread.id = lead conversationId）
     * @param agentId   智能体 id（读其 agent-def 的 capabilities.rating 判断是否启用）
     * @return {sessionId, agentId, ratingEnabled, result(最新 rating_completed 行 artifact 反序列化，空占位 Map),
     *          events(readBySession 全量)}
     */
    @GetMapping("/sessions/{sessionId}")
    public ResponseEntity<Map<String, Object>> session(
            @PathVariable String sessionId,
            @RequestParam(required = false) String agentId) {
        // ⚠ agentId 必填：防无主查询（有意偏离 CitationController 的 required=false，文档注明）
        if (agentId == null || agentId.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "agentId 必填"));
        }

        // F8：前缀兜底仅用于定位归属 agent 记录；门控值严格取定位记录 definition_json 的 capabilities.rating
        AgentDefinitionEntity entity = locateAgent(agentId).orElse(null);
        boolean isRatingEnabled = ratingEnabledOf(entity);

        List<RatingEvent> events = RatingEventRecorder.readBySession(sessionId);
        RatingResult latest = latestCompleted(events).orElse(null);
        return ResponseEntity.ok(Map.of(
                "sessionId", sessionId,
                "agentId", agentId,
                "ratingEnabled", isRatingEnabled,
                // 空 result 占位（Map.of 不可存 null），不 500
                "result", latest != null ? latest : Map.of(),
                "events", events == null ? List.of() : events
        ));
    }

    /**
     * 定位归属 agent 记录（评审 B：门控口径与运行时 {@code AgentBuilderService.getByAgentId} 一致——
     * 都只认 {@code status=published} 的最新定义，draft 实例不算）。
     * 
     * <p>精确 agentId+published 优先；精确无记录才用 {@code agentId_} 前缀取最新 published 实例兜底
     * （注册实例 id = 基础id_时间戳，能力勾选落在实例上而用户端 thread.agent_type 存基础 id）。
     * 
     * <p>⚠ 永不 500：DB 查询/解析异常一律视为定位失败返回 null（门控降级为未启用），读回不阻断。
     * 
     * <p>⚠ LIKE 注入（评审 G）：前缀查询把 {@code agentId+"_"} 拼进 LIKE 模式，agentId 含 {@code %}
     * 会扩成全表扫描——检测到即跳过前缀兜底（精确精确都查不到就返回 null）。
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
                return Optional.empty(); // LIKE 通配注入防护
            }
            return agentDefRepo
                    .findFirstByAgentIdStartingWithAndStatusOrderByUpdatedAtDesc(agentId + "_", "published");
        } catch (DataAccessException e) {
            log.warn("[rating] failed to locate agent record [{}]: {}",
                    agentId, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /**
     * 手解 definition_json 的 capabilities.rating（asBoolean(false)：新 def 显式不勾 / 旧 def 无键都=false）。 
     *
     * @param entity 实体。
     * @return 返回处理结果。
     */
    private boolean ratingEnabledOf(AgentDefinitionEntity entity) {
        if (entity == null || entity.getDefinitionJson() == null) {
            return false;
        }
        try {
            JsonNode root = MAPPER.readTree(entity.getDefinitionJson());
            return root.path("capabilities").path("rating").asBoolean(false);
        } catch (JsonProcessingException ignored) {
            // definition_json 解析失败视为未启用（不阻断）
            return false;
        }
    }

    /**
     * 取事件流里最新一条 RATING_COMPLETED 的 artifact 反序列化（readBySession 按 id 升序，最后一条即最新）。 
     *
     * @param events 事件。
     * @return 返回处理结果。
     */
    private Optional<RatingResult> latestCompleted(List<RatingEvent> events) {
        if (events == null || events.isEmpty()) {
            return Optional.empty();
        }
        RatingResult latest = null;
        for (RatingEvent e : events) {
            if (!RatingEvent.ACTION_COMPLETED.equals(e.getAction())) {
                continue;
            }
            String artifact = e.getArtifact();
            if (artifact == null || artifact.isBlank()) {
                latest = null;   // 有 COMPLETED 但 artifact 空 → 视为无结果，继续找下一条
                continue;
            }
            try {
                latest = MAPPER.readValue(artifact, RatingResult.class);
            } catch (JsonProcessingException ignored) {
                latest = null;   // artifact 反序列化失败 → 无 result（不阻断，events 仍全量返回）
            }
        }
        return Optional.ofNullable(latest);
    }
}
