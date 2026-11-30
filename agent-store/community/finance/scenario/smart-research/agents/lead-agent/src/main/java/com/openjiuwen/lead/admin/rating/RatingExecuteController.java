/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.rating;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.framework.eventlog.EventVocab;
import com.openjiuwen.framework.rating.RatingEvent;
import com.openjiuwen.framework.rating.RatingEventRecorder;
import com.openjiuwen.framework.rating.RatingEngineService;
import com.openjiuwen.framework.rating.RatingFailure;
import com.openjiuwen.framework.rating.RatingRequest;
import com.openjiuwen.framework.rating.RatingResult;
import com.openjiuwen.framework.rating.engine.DimensionJudge;
import com.openjiuwen.framework.rating.engine.LlmChat;
import com.openjiuwen.framework.rating.engine.MultiJudge;
import com.openjiuwen.framework.rating.engine.StandardsStore;
import com.openjiuwen.gateway.route.LlmParams;
import com.openjiuwen.lead.admin.agentbuilder.AgentBuilderService;
import com.openjiuwen.lead.admin.agentbuilder.AgentDefinitionEntity;
import com.openjiuwen.lead.conversation.ConversationService;
import com.openjiuwen.mvp.ProxyLlmClient;
import com.openjiuwen.mvp.model.AgentDefinition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * RatingExecuteController — 对外评分 API 文本端点（spec §8，:8000 继任）。
 * 
 * <p>{@code POST /api/rating/rate}：body {text, standard_id?, session_id?, ground?, run_id?}，
 * 薄包装 {@code RatingService}（进程内 {@code RatingEngineService}）。响应 = {@link RatingResult}
 * JSON（snake_case 键，与评分 artifact 同形——读回端点反序列化兼容，见 {@link RatingController}）。
 * 
 * <p><b>鉴权</b>：/api/* 未匹配路径 JWT 必需（JwtAuthFilter rule 4，登录即可），无需另写。
 * 
 * <p><b>judge 身份链</b>（spec §5 S6，与 LeadDeepAgentRunner 换装同口径）：session_id →
 * ConversationService.agent_type → AgentBuilderService.getByAgentId → AgentDefinition.getAgentId()
 * （会话写作智能体，注册闸必然通过）；无 session 或解析失败 → RATING_AGENT_ID env /
 * {@code -D rating.agent.id}（显式配置缺省 judge）；仍无 → {@link MultiJudge#disabled()}
 * （LLM 未配置占位路径，评分不阻塞）。裁判模型 = RATING_JUDGE_MODEL_ID 显式沿用（随 body.modelId
 * 上送，代理选模第一优先），temperature 0.4 走 body.params 散值。
 * 
 * <p><b>store 缓存</b>（S7 只读可缓存）：首次请求 lazy 加载一次 {@link StandardsStore}（RATING_RUBRIC →
 * {@code -D rating.rubric} → null 回落 classpath 内置评分卡）；加载失败 → 空 store
 * fail-open，rate 转 PARSE_ERROR 降级。
 * 
 * <p><b>事件落库</b>：session_id 非空时 REQUESTED/COMPLETED/FAILED 经 {@link RatingEventRecorder}
 * 落 rating_event（平台库 REPORT_DB_* 或旧名 EDD_DB_* 未配置静默跳过），供读回端点展示。
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/rating")
public class RatingExecuteController {
    private static final Logger log = LoggerFactory.getLogger(RatingExecuteController.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ConversationService conversationService;
    private final AgentBuilderService agentBuilderService;

    /** 进程内评分卡 store（只读缓存，S7）；judge 每请求按会话解析，故每次构建新 RatingEngineService。 */
    private volatile StandardsStore store;

    public RatingExecuteController(ConversationService conversationService,
                                   AgentBuilderService agentBuilderService) {
        this.conversationService = conversationService;
        this.agentBuilderService = agentBuilderService;
    }

    /**
     * 文本评分：薄包装 RatingService。成功 200 + RatingResult JSON；失败 422 +
     * {error, reason_code}（PARSE_ERROR/TIMEOUT 等，调用方按 ReasonCode 转降级）。
     *
     * @param body 请求体。
     * @return 返回速率的结果。
     */
    @PostMapping("/rate")
    public ResponseEntity<Object> rate(@RequestBody Map<String, Object> body) {
        String text = stringOf(body.get("text")).orElse(null);
        if (text == null || text.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "text 必填（待评分报告全文）"));
        }
        String sessionId = stringOf(body.get("session_id")).orElse(null);
        String runId = stringOf(body.get("run_id")).orElse(null);
        if (runId == null || runId.isBlank()) {
            runId = UUID.randomUUID().toString();
        }

        boolean hasSession = sessionId != null && !sessionId.isBlank();
        if (hasSession) {
            record(sessionId, new RatingEvent(runId, sessionId, RatingEvent.ACTION_REQUESTED,
                    "文本端点发起评分（会话 " + sessionId + "）", null, null, null, null, null,
                    EventVocab.LEVEL_AUDIT));
        }

        String standardId = stringOf(body.get("standard_id")).orElse(null);
        String ground = stringOf(body.get("ground")).orElse(null);
        RatingRequest request = new RatingRequest();
        request.setSessionId(sessionId);
        request.setReportText(text);
        request.setStandardId(standardId);
        request.setGround(ground);
        request.setRunId(runId);
        // 无 SSE 通道：进度仅日志留痕（保活语义本就属于会话内工具路径，端点同步返回无需保活）
        request.setProgressCallback(msg -> log.info("[RatingExecuteController] {}", msg));

        try {
            RatingResult result = new RatingEngineService(store(), resolveJudge(sessionId))
                    .rate(request);
            if (hasSession) {
                record(sessionId, new RatingEvent(runId, sessionId, RatingEvent.ACTION_COMPLETED,
                        "评分完成", null, null, toJson(result).orElse(null), null, result.getGate(),
                        EventVocab.LEVEL_AUDIT));
            }
            return ResponseEntity.ok(result);
        } catch (RatingFailure f) {
            if (hasSession) {
                record(sessionId, new RatingEvent(runId, sessionId, RatingEvent.ACTION_FAILED,
                        "评分失败", f.getReason().name(), f.getDetail(), null, null, null,
                        EventVocab.LEVEL_AUDIT));
            }
            return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY).body(Map.of(
                    "error", f.getMessage(),
                    "reason_code", f.getReason().name()));
        } catch (IllegalStateException | IllegalArgumentException e) {
            // 边界兜底：评分引擎执行（并发判定中断/参数非法）失败，统一映射 500
            log.warn("[RatingExecuteController] rating failed run={}: {}", runId, e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of(
                    "error", "评分内部异常: " + e.getMessage()));
        }
    }

    // ── judge 身份链（spec §5 S6） ──

    private DimensionJudge resolveJudge(String sessionId) {
        String agentId = resolveJudgeAgentId(sessionId).orElse(null);
        if (agentId == null || agentId.isBlank()) {
            log.warn("[RatingExecuteController] judge identity unresolved (no session / "
                    + "RATING_AGENT_ID unset), using disabled placeholder path (50-point placeholder)");
            return MultiJudge.disabled();
        }
        String modelId = resolveRatingJudgeModelId().orElse(null);
        ProxyLlmClient base = new ProxyLlmClient(agentId).withSessionId(sessionId)
                .withParams(LlmParams.ofTemperature(0.4));
        final ProxyLlmClient proxy = (modelId != null && !modelId.isBlank())
                ? base.withModelId(modelId) : base;
        LlmChat chat = (prompt, temperature) -> proxy.invoke(prompt);
        return new MultiJudge(chat);
    }

    /**
     * 会话 → 注册 agent def → agentId；无 session / 解析失败 → RATING_AGENT_ID / -D rating.agent.id；仍无 → null（disabled）。 
     *
     * @param sessionId 会话ID。
     * @return 返回处理结果。
     */
    private Optional<String> resolveJudgeAgentId(String sessionId) {
        if (sessionId != null && !sessionId.isBlank()) {
            Optional<String> agentId = resolveAgentIdBySession(sessionId);
            if (agentId.isPresent() && !agentId.get().isBlank()) {
                return agentId;
            }
        }
        String env = System.getenv("RATING_AGENT_ID");
        if (env != null && !env.isBlank()) {
            return Optional.of(env.trim());
        }
        String prop = System.getProperty("rating.agent.id");
        if (prop != null && !prop.isBlank()) {
            return Optional.of(prop.trim());
        }
        return Optional.empty();
    }

    /**
     * 与 OrchestratorController.resolveDefBySession 同链（会话→agent def，不要求 agent 在线）。 
     *
     * @param sessionId 会话ID。
     * @return 返回会话对应的结果。
     */
    private Optional<String> resolveAgentIdBySession(String sessionId) {
        try {
            Optional<Map<String, Object>> conv = conversationService.get(sessionId);
            if (conv.isEmpty()) {
                return Optional.empty();
            }
            Object at = conv.get().get("agent_type");
            if (!(at instanceof String agentType) || agentType.isBlank()) {
                return Optional.empty();
            }
            AgentDefinitionEntity defEntity = agentBuilderService.getByAgentId(agentType);
            if (defEntity == null) {
                return Optional.empty();
            }
            return Optional.ofNullable(MAPPER.readValue(defEntity.getDefinitionJson(), AgentDefinition.class)
                    .getAgentId());
        } catch (IOException | DataAccessException | IllegalArgumentException e) {
            // 边界兜底：会话/agent-def 读库（DAO）+ Jackson 解析（IO）+ 非法入参，解析失败降级 disabled
            log.warn("[RatingExecuteController] failed to resolve agentId by session={}: {}",
                    sessionId, e.getMessage());
            return Optional.empty();
        }
    }

    // ── store 缓存（S7 只读） ──

    private StandardsStore store() {
        StandardsStore s = store;
        if (s == null) {
            synchronized (this) {
                s = store;
                if (s == null) {
                    s = loadStore();
                    store = s;
                }
            }
        }
        return s;
    }

    /**
     * RATING_RUBRIC env → -D rating.rubric → null 回落 classpath 内置评分卡（framework-rating jar）。 
     *
     * @return 返回负载存储的结果。
     */
    private StandardsStore loadStore() {
        Path rubric = resolveRubricPath().orElse(null);
        try {
            StandardsStore loaded = StandardsStore.load(rubric, null);
            log.info("[RatingExecuteController] rating engine assembled: rubric={} cards={}",
                    rubric, loaded.list().size());
            return loaded;
        } catch (IOException e) {
            // 边界兜底：评分卡文件读取/解析（IO）失败，回退 classpath 内置评分卡
            log.warn("[RatingExecuteController] failed to load rubric ({}), fall back to classpath "
                    + "built-in cards; rating unavailable, degrade to PARSE_ERROR", e.getMessage());
            try {
                return StandardsStore.load(null, null);
            } catch (IOException e2) {
                // 边界兜底：classpath 内置评分卡读取（IO）也失败，向上抛明确状态异常
                throw new IllegalStateException("评分卡加载失败且 classpath 兜底也失败", e2);
            }
        }
    }

    /**
     * 与 LeadDeepAgentRunner.resolveRubricPath 同逻辑（复制保留，runner 为进程内私有 helper）；null 回落 classpath 内置。 
     *
     * @return 返回处理结果。
     */
    private static Optional<Path> resolveRubricPath() {
        String env = System.getenv("RATING_RUBRIC");
        if (env != null && !env.isBlank()) {
            Path p = Path.of(env);
            if (Files.exists(p)) {
                return Optional.of(p);
            }
            log.warn("[RatingExecuteController] RATING_RUBRIC path not found: {}, fall back to classpath built-in",
                env);
        }
        String prop = System.getProperty("rating.rubric");
        if (prop != null && !prop.isBlank()) {
            Path p = Path.of(prop);
            if (Files.exists(p)) {
                return Optional.of(p);
            }
        }
        return Optional.empty();
    }

    /**
     * 评分裁判模型：RATING_JUDGE_MODEL_ID env → -D rating.judge.model.id；都未配返回 null（不覆盖，代理回落会话/岗位链）。 
     *
     * @return 返回处理结果。
     */
    private static Optional<String> resolveRatingJudgeModelId() {
        String env = System.getenv("RATING_JUDGE_MODEL_ID");
        if (env != null && !env.isBlank()) {
            return Optional.of(env.trim());
        }
        String prop = System.getProperty("rating.judge.model.id");
        if (prop != null && !prop.isBlank()) {
            return Optional.of(prop.trim());
        }
        return Optional.empty();
    }

    // ── 事件落库（fire-and-forget） ──

    private void record(String sessionId, RatingEvent event) {
        RatingEventRecorder.record(sessionId, event);
    }

    private static Optional<String> toJson(RatingResult result) {
        try {
            return Optional.of(MAPPER.writeValueAsString(result));
        } catch (JsonProcessingException e) {
            return Optional.empty();
        }
    }

    /**
     * body 值安全转字符串（G.MET.06：return 不再返回 null 字面量，改 Optional 契约）。
     *
     * @param v 原始值。
     * @return 字符串形式；v 为 null（或其 toString 为 null）时为空 Optional。
     */
    private static Optional<String> stringOf(Object v) {
        return v == null ? Optional.empty() : Optional.ofNullable(v.toString());
    }
}
