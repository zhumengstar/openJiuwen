/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.optimization;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.framework.quality.finding.QualityFindingsStore;
import com.openjiuwen.framework.quality.QualityOptimizeState;
import com.openjiuwen.framework.rating.GroundFreshness;
import com.openjiuwen.framework.rating.RatingEvent;
import com.openjiuwen.framework.rating.RatingEventRecorder;
import com.openjiuwen.lead.admin.agentbuilder.AgentDefinitionEntity;
import com.openjiuwen.lead.admin.agentbuilder.AgentDefinitionRepository;
import com.openjiuwen.lead.conversation.ConversationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * 优化中心聚合视图 API（C7-T7.1，实施方案 §四.1：三源投影 SuggestionRecord，只读零新存储）。
 * 
 * <p><b>GET /api/optimization-center?sessionId=&amp;agentId=</b> 返回一份「优化中心」读侧清单：
 * <ul>
 *   <li>{@code chainA}——阶段1 快照（{@link QualityOptimizeState}，进程内存同 JVM 直读）投影为
 *       四态可批表条目（NARRATIVE 可批 / JUDGED_OVERRIDE 给值后可批 / ADVISORY 不可批）；
 *       无未过期快照时条目空 + 如实 reason（禁静默重建，TTL 30min 语义）。</li>
 *   <li>{@code facts}——最新批次质检事实计数（恒以 quality_findings DB 口径为源，快照派生会漂
 *       LLM 语义层滤除行与刷新时点；未配置/异常 fail-open→factsAvailable=false，
 *       「无事实断言可给」非「无违规」声明）。</li>
 *   <li>{@code chainB}——最近 {@code REWRITE_PLAN_CREATED} artifact（写侧已机械校验的
 *       SuggestionRecord 契约 JSON）透传，附 plan runId 供批后账本关联。</li>
 *   <li>{@code groundFreshness}——P1 三态（{@link GroundFreshness} 一份实现两处用）+
 *       def 键 {@code ground_stale_policy}（手解 definition_json，默认 warn 不解锁任何自动行为；
 *       require=监管档预留默认关，附录C 定案）。</li>
 * </ul>
 * 
 * <p><b>本端点纯只读</b>：无写路径、不建第三套存储（读侧投影防双写漂移，实施方案 §四.1）；
 * 批执行沿用既有 quality_optimize 阶段2 / start_report rewrite_chapters 通道（T7.3/T7.4，不在本片）。
 * 
 * <p>门控（D5）：{@code optimizationEnabled = capabilities.quality_gate || capabilities.rating}
 * ——挂任一能力即出，不按场景白名单；与 {@code RatingController} 同法手解 raw definition_json
 * （防模型字段没回读到），前缀兜底仅定位归属记录。⚠ agentId/sessionId 均必填（防无主查询）。
 * ⚠ 永不 500：各源独立 fail-open，单源失败如实降级不阻断整视图。
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/optimization-center")
public class OptimizationCenterController {
    private static final Logger log = LoggerFactory.getLogger(OptimizationCenterController.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final AgentDefinitionRepository agentDefRepo;
    private final ConversationService conversationService;

    public OptimizationCenterController(AgentDefinitionRepository agentDefRepo,
                                        ConversationService conversationService) {
        this.agentDefRepo = agentDefRepo;
        this.conversationService = conversationService;
    }

    /**
     * 三源投影 + 新鲜度判定的只读清单（形态详见类注释；JSON 键=读侧契约，改动扫双侧）。 
     *
     * @param sessionId 会话ID。
     * @param agentId 智能体ID。
     * @return 返回处理结果。
     */
    @GetMapping
    public ResponseEntity<Map<String, Object>> view(
            @RequestParam(required = false) String sessionId,
            @RequestParam(required = false) String agentId) {
        if (agentId == null || agentId.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "agentId 必填"));
        }
        if (sessionId == null || sessionId.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "sessionId 必填"));
        }

        JsonNode defRoot = definitionRoot(locateAgent(agentId).orElse(null)).orElse(null);
        boolean isOptimizationEnabled = defRoot != null
                && (defRoot.path("capabilities").path("quality_gate").asBoolean(false)
                    || defRoot.path("capabilities").path("rating").asBoolean(false));
        String policy = GroundFreshness.normalizePolicy(
                defRoot == null ? null : defRoot.path("ground_stale_policy").asText(null));

        QualityOptimizeState.PendingChecklist snapshot = QualityOptimizeState.pending(sessionId);
        // isReadable=false 事件流不可读；true+空表=可读但确证无事件（两种语义分开，评审收编）
        SourceResult<RatingEvent> events = safeEvents(sessionId);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("sessionId", sessionId);
        resp.put("agentId", agentId);
        resp.put("optimizationEnabled", isOptimizationEnabled);
        resp.put("chainA", chainA(sessionId, snapshot, events));
        resp.put("chainB", chainB(events));
        resp.put("groundFreshness", groundFreshness(sessionId, events, policy));
        return ResponseEntity.ok(resp);
    }

    // ── 源①：A 链（阶段1 快照投影 + 事实计数） ──

    private Map<String, Object> chainA(String sessionId, QualityOptimizeState.PendingChecklist snapshot,
                                       SourceResult<RatingEvent> eventsResult) {
        List<RatingEvent> events = eventsResult.items();
        Map<String, Object> a = new LinkedHashMap<>();
        OptimizationCenterProjection.AProjection p =
                OptimizationCenterProjection.projectChecklist(snapshot, sessionId);
        // C7-T7.5 代查候选注入（只读投影）：FACT_CANDIDATE 最新候选按 findingId 挂到条目 candidate 键；
        // 事件流不可读（eventsResult.isReadable()=false）=candidate 恒缺（不可读≠真无，面板降级为「代查后可见」提示）。
        OptimizationCenterProjection.CandidatesProjection cands =
                OptimizationCenterProjection.projectCandidates(events);
        for (Map<String, Object> item : p.items()) {
            Map<String, Object> c = cands.byFinding().get(item.get("findingId"));
            if (c != null) {
                item.put("candidate", c);
            }
        }
        a.put("items", p.items());
        a.put("skippedUnmappable", p.skippedUnmappable());
        a.put("candidateEventsAvailable", eventsResult.isReadable());
        a.put("candidateDirty", cands.dirtySkipped());
        a.put("checklistPending", snapshot != null);
        if (snapshot != null) {
            // batchExecutable=存在可直接批条目（NARRATIVE）；③类待给值/源数据类各有通道，不算可批
            boolean hasBatchable = p.items().stream().anyMatch(i -> Boolean.TRUE.equals(i.get("batchable")));
            a.put("ticketNo", snapshot.ticketNo());
            a.put("snapshotAgeMs", Math.max(0, System.currentTimeMillis() - snapshot.createdAt()));
            a.put("batchExecutable", hasBatchable);
            a.put("reason", hasBatchable ? null
                    : "清单无可直接批条目（③类栏位需填修正值后可批，源数据类走修复/代查通道——见逐项 batchable）。");
        } else {
            a.put("ticketNo", null);
            a.put("batchExecutable", false);
            a.put("reason", "无待确认清单——快照为进程内存态（TTL 30min）；从未质检/全部通过/"
                    + "仅源数据类不可批项（纯 ADVISORY 会话不落快照）/已消费或过期，均为本态。"
                    + "需要时回复「优化清单」重新生成后再批执行。");
        }
        // T7.3 批执行回执（逐项账本只读呈，spec §四.3）：event_log 的 QA_OPTIMIZE 最新一条。
        // 「不可读」（event_log 未配置）与「确证无回执」分开呈——同 facts/events 契约1 纪律。
        SourceResult<com.openjiuwen.framework.eventlog.EventLog> optimizeEventsResult =
                safeOptimizeEvents(sessionId);
        List<com.openjiuwen.framework.eventlog.EventLog> optimizeEvents = optimizeEventsResult.items();
        boolean isOptimizeEventsReadable = optimizeEventsResult.isReadable();
        a.put("optimizeEventsAvailable", isOptimizeEventsReadable);
        a.put("lastOptimize", isOptimizeEventsReadable
                ? OptimizationCenterProjection.projectOptimizeReceipt(optimizeEvents)
                : Map.of("present", false, "note",
                    "event_log 不可读（未配置/异常）——无法断言有无批执行回执，非「无回执」。"));
        // facts 恒以 quality_findings 最新批（DB 口径）为源——不用快照 findings 派生：快照含
        // persistable() 滤除的 LLM 语义层行（global_consistency 等）且复跑刷新后不回填，口径会漂（评审收编）。
        SourceResult<com.openjiuwen.framework.quality.QualityFinding> factFindingsResult =
                safeFindings(sessionId);
        boolean isFactsAvailable = factFindingsResult.isReadable();
        a.put("factsAvailable", isFactsAvailable);
        a.put("facts", isFactsAvailable
                ? QualityFindingsStore.countSeverity(factFindingsResult.items())
                : QualityFindingsStore.FactCounts.ZERO);
        return a;
    }

    // ── 源②：B 链（最近 REWRITE_PLAN_CREATED artifact 透传） ──

    private Map<String, Object> chainB(SourceResult<RatingEvent> eventsResult) {
        List<RatingEvent> events = eventsResult.items();
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("eventsAvailable", eventsResult.isReadable());
        if (!eventsResult.isReadable()) {
            // 「不可读」与「真为零」分开呈（契约1）：不能让读库故障冒充「尚无评分优化意见」
            b.put("present", false);
            b.put("items", List.of());
            b.put("note", "rating_event 流不可读（DB 未配置或查询失败）——无法断言有无评分优化意见，"
                    + "请稍后重试，勿据此重新生成计划。");
            return b;
        }
        RatingEvent plan = OptimizationCenterProjection.lastEventWithArtifact(
                events, RatingEvent.ACTION_REWRITE_PLAN_CREATED);
        if (plan == null) {
            b.put("present", false);
            b.put("items", List.of());
            b.put("note", "尚无评分优化意见（先「按评分建议生成修改意见」）");
            return b;
        }
        Optional<JsonNode> items = OptimizationCenterProjection.parsePlanItems(plan.getArtifact());
        b.put("present", true);
        b.put("planRunId", plan.getRunId());          // 批执行账本关联锚（实施方案 §四.3）
        b.put("planCreatedAt", plan.getCreatedAt());  // 计划时点如实呈（新旧交判读方，时效硬校验=写侧/复评面）
        // T7.4 清单指纹（面板 B 勾选话术必带——写侧 planFpOf 同一推导跨模块引用，防展示/校验漂移）
        b.put("planFp", com.openjiuwen.mvp.runtime.tool.orchestration.StartReportTool
                .planFpOf(plan.getRunId()));
        // T7.4 执行回执（runId 钉本计划：再生成=脱钩重批；batchTag 供面板跨链聚合比对）
        b.put("lastExecuted", OptimizationCenterProjection.projectExecutedReceipt(events, plan.getRunId()));
        JsonNode planItems = items.orElse(null);
        b.put("items", planItems == null ? List.of() : planItems);
        b.put("parseFailed", planItems == null);           // 解析失败如实呈，不静默当空清单
        return b;
    }

    // ── 源③：P1 事实底座新鲜度（一份实现两处用——本读侧 + T7.4 复评提示句） ──

    private Map<String, Object> groundFreshness(String sessionId, SourceResult<RatingEvent> eventsResult,
                                                String policy) {
        boolean isEventsReadable = eventsResult.isReadable();
        List<RatingEvent> events = eventsResult.items();
        RatingEvent ground = isEventsReadable ? OptimizationCenterProjection.lastEvent(
                events, RatingEvent.ACTION_GROUND_APPLIED) : null;
        OptionalLong groundMsOpt = ground == null ? OptionalLong.empty()
                : OptimizationCenterProjection.parseDbTimestamp(ground.getCreatedAt());
        Long groundMs = groundMsOpt.isPresent() ? Long.valueOf(groundMsOpt.getAsLong()) : null;
        // 事件流不可读→不可证无底座，按保守分支走 STALE（EMPTY 只留给「确证无底座」，评审收编）
        OptionalLong editMsOpt = readChapterEditMs(sessionId);
        Long editMs = editMsOpt.isPresent() ? Long.valueOf(editMsOpt.getAsLong()) : null;
        GroundFreshness.State state = GroundFreshness.decide(
                isEventsReadable ? (ground != null) : true, groundMs, editMs);
        Map<String, Object> g = new LinkedHashMap<>();
        g.put("state", state.name());
        g.put("policy", policy);
        g.put("eventsAvailable", isEventsReadable);
        g.put("groundAppliedAt", ground == null ? null : ground.getCreatedAt());
        g.put("lastChapterEditAtMs", editMs);
        g.put("precision", "session-level");   // 章级指纹=提案 P2（Wave 3 后 backlog），如实标精度
        g.put("note", "STALE=评分事实底座应用后章正文又被编辑过，或任一证明不了（保守提示：正文时点/"
                + "ground 时点/事件流不可读均入 STALE 分支）；warn 档只提示不自动重检/不拒评（附录C 明确不做面锁定）。");
        return g;
    }

    /**
     * 章正文最后编辑时点；会话消息不可读→null（判定走保守分支）。 
     *
     * @param sessionId 会话ID。
     * @return 返回处理结果。
     */
    private OptionalLong readChapterEditMs(String sessionId) {
        try {
            return OptimizationCenterProjection.maxChapterEditMs(conversationService.getMessages(sessionId));
        } catch (DataAccessException e) {
            // 边界兜底：会话消息读库（DAO）失败 → 编辑时点不可证，判定走保守分支
            return OptionalLong.empty();
        }
    }

    // ── fail-open 取数 ──

    /**
     * {@code isReadable=false}=事件流不可读（未配置/查询异常）；{@code true+空表}=可读但确证无事件
     * （两种语义分开，契约1）。
     * T7.3 评审收编：走 Strict 版——宽容版吞异常返空/部分表，这里的 catch 永不到货，
     * 「配置了但查询瞬断」会冒充确证空清单（chainB/ground 两条下游全被假阴性污染）。
     *
     * @param sessionId 会话ID。
     * @return 事件流取数结果；isReadable=false 表示不可读。
     */
    private static SourceResult<RatingEvent> safeEvents(String sessionId) {
        try {
            List<RatingEvent> events = RatingEventRecorder.readBySessionStrict(sessionId);
            return events == null ? SourceResult.<RatingEvent>unreadable() : new SourceResult<>(true, events);
        } catch (IllegalStateException e) {
            // 边界兜底：recorder 未配置/查询失败（Strict 版统一包装为 IllegalStateException）
            return SourceResult.unreadable();
        }
    }

    /**
     * {@code isReadable=false}=不可读（未配置/异常）→ optimizeEventsAvailable=false；
     * {@code true+空表}=确证本会话无批执行回执。
     *
     * @param sessionId 会话ID。
     * @return 批执行回执事件取数结果；isReadable=false 表示不可读。
     */
    private static SourceResult<com.openjiuwen.framework.eventlog.EventLog> safeOptimizeEvents(
            String sessionId) {
        try {
            List<com.openjiuwen.framework.eventlog.EventLog> events =
                    com.openjiuwen.framework.eventlog.EventLogRecorder.readBySessionAndTypeStrict(
                            sessionId, com.openjiuwen.framework.eventlog.EventLog.TYPE_QA_OPTIMIZE);
            return events == null ? SourceResult.<com.openjiuwen.framework.eventlog.EventLog>unreadable()
                    : new SourceResult<>(true, events);
        } catch (IllegalStateException e) {
            // 边界兜底：recorder 未配置/查询失败（Strict 版统一包装为 IllegalStateException）
            return SourceResult.unreadable();
        }
    }

    /**
     * {@code isReadable=false}=不可读（未配置/异常）→ factsAvailable=false；
     * {@code true+空表}=真无未修事实（两种语义分开）。
     *
     * @param sessionId 会话ID。
     * @return 质检事实取数结果；isReadable=false 表示不可读。
     */
    private static SourceResult<com.openjiuwen.framework.quality.QualityFinding> safeFindings(
            String sessionId) {
        try {
            List<com.openjiuwen.framework.quality.QualityFinding> findings =
                    QualityFindingsStore.readBySessionStrict(sessionId);
            return findings == null ? SourceResult.<com.openjiuwen.framework.quality.QualityFinding>unreadable()
                    : new SourceResult<>(true, findings);
        } catch (IllegalStateException e) {
            // 边界兜底：store 未配置/查询失败（Strict 版统一包装为 IllegalStateException）
            return SourceResult.unreadable();
        }
    }

    /**
     * fail-open 取数结果（G.MET.06 整改：方法不再返回 Optional 集合）。isReadable=false=源不可读
     * （未配置/异常，items 恒空表）；true=可读，items 可为空表（确证无数据）——两种语义分开（契约1）。
     *
     * @param isReadable 数据源是否可读。
     * @param items 读到的数据（不可读时为空表）。
     * @param <T> 条目类型。
     */
    private record SourceResult<T>(boolean isReadable, List<T> items) {
        /**
         * 不可读结果（未配置/查询异常）。
         *
         * @param <E> 条目类型。
         * @return 不可读的空结果。
         */
        static <E> SourceResult<E> unreadable() {
            return new SourceResult<>(false, List.of());
        }
    }

    // ── agent 定位与 definition_json 手解（与 RatingController 同法：精确 published 优先，
    //    前缀兜底仅定位归属记录；LIKE 通配防护；永不 500） ──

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
            log.warn("[optimization-center] failed to locate agent record [{}]: {}",
                    agentId, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private Optional<JsonNode> definitionRoot(AgentDefinitionEntity entity) {
        if (entity == null || entity.getDefinitionJson() == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(MAPPER.readTree(entity.getDefinitionJson()));
        } catch (JsonProcessingException ignored) {
            return Optional.empty();
        }
    }
}
