/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.tokenusage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.openjiuwen.gateway.client.LlmGatewayClient;
import com.openjiuwen.gateway.config.ModelConfigEntity;
import com.openjiuwen.gateway.config.ModelConfigRepository;
import com.openjiuwen.gateway.route.LlmParams;
import com.openjiuwen.lead.orchestrator.RegistryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * LLM 代理网关（M2 薄壳化）——子 Agent / 意图识别统一调 /api/llm/chat。
 * 上游转发/SSE 透传/usage 解析/失败分类/记账已收编 gateway {@link LlmGatewayClient}（记账带
 * agentId/role/routeKey=proxy/provider），本类只剩：身份校验 + 选模型 + 调 gateway + SSE 事件装配。
 * 
 * <p><b>密钥收口</b>:模型 apiKey 只在 lead-agent(ModelConfig 加密存),不下发给子 Agent。
 * 子 Agent 调本端点不传密钥(内网信任),lead-agent 按 role 查 ModelConfig 拿密钥调上游。
 * 子 Agent 不再经 /registry/model-config 拿 apiKey(该端点 apiKey 字段废弃/脱敏)。
 * 
 * <p><b>屏蔽差异</b>:子 Agent 只管发 OpenAI 格式 messages(content 可为字符串=文本,或数组=多模态
 * [{type:"text",...},{type:"image_url",...}]),代理透传不硬解析 content 结构,为多模态留口子。
 * 上游需是 OpenAI 兼容端点(各厂商协议方言由 ApiFormatDetector 按 base-url/模型名自动推导)。
 *
 * @since v1.0.0
 */
@RestController
public class LlmProxyController {
    private static final Logger log = LoggerFactory.getLogger(LlmProxyController.class);

    private final ModelConfigRepository repo;
    private final RegistryService registry;
    private final LlmGatewayClient gateway;

    /** M3 会话覆盖查询（写作模型卡写 conversation.model_config_id，代理通道最优先查它）。 */
    private final com.openjiuwen.lead.conversation.ConversationService conversationService;

    /** 平台默认模型活数据源：按 agentId 解析失败时的兜底，口径与 ModelRouter 回落链一致。 */
    private final com.openjiuwen.gateway.route.RouteService routeService;

    /** 流式 LLM 代理端点专用：异步执行 SSE 透传（不阻塞 Servlet 容器线程，参考 OrchestratorController.streamExec）。 */
    private final SimpleAsyncTaskExecutor streamExec = new SimpleAsyncTaskExecutor("llm-stream-");

    public LlmProxyController(ModelConfigRepository repo, RegistryService registry, LlmGatewayClient gateway,
                              com.openjiuwen.lead.conversation.ConversationService conversationService,
                              com.openjiuwen.gateway.route.RouteService routeService) {
        this.repo = repo;
        this.registry = registry;
        this.gateway = gateway;
        this.conversationService = conversationService;
        this.routeService = routeService;
    }

    /**
     * LLM 代理聊天。
     * <p><b>身份校验</b>:agentId 必须在 RegistryService 已注册且 online,未注册/离线拒绝(401)。
     * 不传密钥(内网信任),但身份必须合法——防未授权调用。
     *
     * @param body {role, agentId, messages, temperature?}
     *             messages: OpenAI 格式 [{role,content}, ...],content 可为字符串或数组(多模态)
     * @return {content, usage:{prompt,completion,total}, model}
     */
    @PostMapping("/api/llm/chat")
    public Map<String, Object> chat(@RequestBody Map<String, Object> body) {
        ProxyRequest req = parseRequest(body);
        if (req.messages() == null) {
            return Map.of("error", "messages 不能为空");
        }
        // 选模型：role/岗位框架侧分配——不用 body 的 role（子智能体自报，可能和岗位不一致），
        // 改用 registry.findBoundRoles(agentId) 反查框架侧绑定的岗位，按岗位匹配 model_config.roles。
        // 多岗位：取第一个匹配到模型配置的岗位；都不匹配走 default 兜底。
        List<String> boundRoles = registry.findBoundRoles(req.agentId());
        if (boundRoles.isEmpty() && req.role() != null && !req.role().isBlank()) {
            log.debug("LLM proxy: agentId={} no framework-side role binding, body role={} ignored (role assigned by "
                    + "framework)", req.agentId(), req.role());
        }
        ModelConfigEntity chosen;
        try {
            chosen = resolveModel(req, boundRoles);
        } catch (ModelSelectionException e) {
            return Map.of("error", e.getMessage());
        }
        if (chosen == null) {
            return Map.of("error", "无可用模型配置(agentId=" + req.agentId() + " boundRoles=" + boundRoles + ")");
        }
        return callGateway(chosen, req, boundRoles);
    }

    /**
     * LLM 代理流式聊天：逐 token（SSE event:token）透传给调用方，供子 Agent 写作层打字机式输出。
     * <p>身份校验/选模型同 {@link #chat}；上游转发收编 gateway（stream:true + include_usage，
     * HTTP/1.1 逐路独立连接），本类只做 SSE 事件装配。
     *
     * @param body {role, agentId, messages, temperature?, modelId?}
     * @return SseEmitter：event:token data:{content} 逐 token；event:done 结束；event:error 失败
     */
    @PostMapping(value = "/api/llm/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@RequestBody Map<String, Object> body) {
        ProxyRequest req = parseRequest(body);
        SseEmitter emitter = new SseEmitter(2_400_000L);  // 40min（长报告 + 流式，对齐 spring.mvc.async.request-timeout）
        if (req.messages() == null) {
            sendStreamError(emitter, "messages 不能为空");
            return emitter;
        }
        // 选模型（同 chat：modelId 优先，否则按岗位，再兜底默认）
        List<String> boundRoles = registry.findBoundRoles(req.agentId());
        ModelConfigEntity chosen;
        try {
            chosen = resolveModel(req, boundRoles);
        } catch (ModelSelectionException e) {
            sendStreamError(emitter, e.getMessage());
            return emitter;
        }
        if (chosen == null) {
            sendStreamError(emitter, "无可用模型配置(agentId=" + req.agentId() + ")");
            return emitter;
        }
        final ModelConfigEntity model = chosen;
        String effectiveRole = boundRoles.isEmpty() ? null : boundRoles.get(0);
        streamExec.execute(() -> gateway.chatStream(model, req.messages(), req.params(),
                new LlmGatewayClient.CallContext(req.sessionId(), req.agentId(), effectiveRole),
                new ProxyStreamListener(emitter)));
        return emitter;
    }

    /**
     * 解析请求体并做身份校验：agentId 必须已注册且 online（401 同步抛出，不进 SSE——调用方直接见 HTTP 401）。
     *
     * @param body 请求体：{role, agentId, messages, temperature?, params?, modelId?, sessionId?}
     * @return 请求上下文快照
     */
    private ProxyRequest parseRequest(Map<String, Object> body) {
        String agentId = str(body.get("agentId")).orElse(null);
        // 请求级参数入口（批1 网关参数方案 §五）：body.params 优先，散 temperature 向后兼容
        // （params 未带 temperature 时用散值兜底；两者都无 → gateway 通道默认 0.0）
        LlmParams reqParams = LlmParams.fromJsonOrNull(body.get("params")).orElse(null);
        Double temperature = body.get("temperature") instanceof Number n ? n.doubleValue() : null;
        if (reqParams != null && reqParams.temperature() == null && temperature != null) {
            reqParams = reqParams.withTemperature(temperature);
        }
        // 身份校验:agentId 必须已注册 online(密钥不下发,但身份必须合法)
        if (agentId == null || agentId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "缺少 agentId");
        }
        RegistryService.AgentEntry entry = registry.get(agentId).orElse(null);
        if (entry == null || !"online".equals(entry.getStatus())) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "未注册或离线的智能体: " + agentId);
        }
        return new ProxyRequest(agentId, body.get("messages"), reqParams,
                str(body.get("sessionId")).orElse(null), str(body.get("modelId")).orElse(null),
                str(body.get("role")).orElse(null));
    }

    /**
     * 选模型：会话覆盖最优先，否则 modelId → 岗位 → 平台默认（口径见 {@link #chooseModel}）。
     *
     * @param req 请求上下文
     * @param boundRoles 框架侧绑定岗位
     * @return 选中的模型；无可用时为 null
     * @throws ModelSelectionException modelId 不可用/无权（文案直接返回给调用方）
     */
    private ModelConfigEntity resolveModel(ProxyRequest req, List<String> boundRoles) throws ModelSelectionException {
        ModelConfigEntity chosen = chooseSessionOverride(req.sessionId()).orElse(null);
        return chosen != null ? chosen : chooseModel(req.agentId(), req.modelId(), boundRoles);
    }

    /**
     * 调网关并装配响应视图（成功记 info 日志，失败降级为错误视图）。
     *
     * @param chosen 选中的模型
     * @param req 请求上下文
     * @param boundRoles 框架侧绑定岗位（首个作为统计/日志用角色）
     * @return {content, usage:{prompt,completion,total}, model}；失败为 {error, content:""}
     */
    private Map<String, Object> callGateway(ModelConfigEntity chosen, ProxyRequest req, List<String> boundRoles) {
        String agentId = req.agentId();
        String effectiveRole = boundRoles.isEmpty() ? null : boundRoles.get(0);  // 统计/日志用
        try {
            LlmGatewayClient.ChatResult r = gateway.chat(chosen, req.messages(), req.params(),
                    new LlmGatewayClient.CallContext(req.sessionId(), agentId, effectiveRole));
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("content", r.content());
            Map<String, Object> usageView = new LinkedHashMap<>();
            usageView.put("prompt", r.promptTokens());
            usageView.put("completion", r.completionTokens());
            usageView.put("total", r.totalTokens());
            result.put("usage", usageView);
            result.put("model", r.model());
            log.info("LLM proxy: agent={} role={} model={} tokens={}", agentId, effectiveRole, r.model(), r.totalTokens(
                    ));
            return result;
        } catch (LlmGatewayClient.LlmGatewayException e) {
            log.warn("LLM proxy failed (agent={} role={} model={}): {}", agentId, effectiveRole, chosen.getModel(),
                    e.getMessage());
            return Map.of("error", "LLM 调用失败: " + e.getMessage(), "content", "");
        }
    }

    /**
     * 代理请求上下文（解析 + 身份校验后的入参快照）。
     *
     * @param agentId 智能体 ID
     * @param messages OpenAI 格式消息（content 可为字符串或数组，允许 null）
     * @param params 请求级网关参数（允许 null，由 gateway 走默认）
     * @param sessionId 会话 ID（允许 null）
     * @param modelId 指定模型 ID（允许 null，按岗位/平台默认选择）
     * @param role body 自报角色（允许 null，仅供调试日志）
     */
    private record ProxyRequest(String agentId, Object messages, LlmParams params, String sessionId,
                                String modelId, String role) {
    }

    /**
     * 流式监听器：把 gateway 回调装配为 SSE 事件（token/thinking/done/error）。
     */
    private final class ProxyStreamListener implements LlmGatewayClient.StreamListener {
        private final SseEmitter emitter;

        /**
         * 构造监听器。
         *
         * @param emitter 本次请求的 SSE 发射器
         */
        ProxyStreamListener(SseEmitter emitter) {
            this.emitter = emitter;
        }

        @Override
        public void onToken(String token) {
            sendStreamToken(emitter, token);
        }

        @Override
        public void onThinking(String delta) {
            sendStreamThinking(emitter, delta);
        }

        @Override
        public void onDone(String mdl, int totalTokens) {
            try {
                emitter.send(SseEmitter.event().name("done")
                        .data(Map.of("model", mdl, "total_tokens", totalTokens)));
                emitter.complete();
            } catch (IOException | IllegalStateException ignored) {
                // 边界兜底：SSE emitter 已关闭后 send/complete 失败属正常，静默忽略
            }
        }

        @Override
        public void onError(String message) {
            sendStreamError(emitter, message);
        }
    }

    // ===================== 选模型（薄壳保留：岗位反查/权限校验依赖 registry+repo）=====================

    /**
     * M3 会话覆盖最优先：请求带 sessionId 且会话绑定了写作模型（用户面写作模型卡写
     * conversation.model_config_id，写入时已校验属主/开放选用）→ 直接选它（此处仅认 active）。
     * 覆盖模型被删/停用 → 返回 null 走常规选模链，不阻断调用。
     *
     * @param sessionId 会话ID。
     * @return 返回选择会话覆盖的结果。
     */
    private Optional<ModelConfigEntity> chooseSessionOverride(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        String overrideId = conversationService.findModelConfigId(sessionId).orElse(null);
        if (overrideId == null || overrideId.isBlank()) {
            return Optional.empty();
        }
        return repo.findById(overrideId).filter(m -> "active".equals(m.getStatus()));
    }

    /**
     * 选模型：modelId 优先（子智能体自决，含岗位权限校验），否则按岗位，
     * 再兜底平台默认（{@link com.openjiuwen.gateway.route.RouteService#platformDefaultConfig()}，
     * 与 ModelRouter 回落链同口径，无 {@code is_default} 行时仍返回第一个 active 模型）。
     *
     * @param agentId 智能体ID。
     * @param modelId 模型ID（为空则按岗位/平台默认选择）。
     * @param boundRoles 当前会话绑定的岗位列表（用于模型权限过滤）。
     * @return 返回选择模型的结果。
     * @throws ModelSelectionException modelId 不可用/无权（返回给调用方的业务错误文案）
     */
    private ModelConfigEntity chooseModel(String agentId, String modelId, List<String> boundRoles)
            throws ModelSelectionException {
        if (modelId != null && !modelId.isBlank()) {
            ModelConfigEntity chosen = chooseModelById(modelId, boundRoles).orElse(null);
            if (chosen == null) {
                throw new ModelSelectionException("模型不可用或无权使用: modelId=" + modelId
                        + " agentId=" + agentId + " boundRoles=" + boundRoles);
            }
            return chosen;
        }
        ModelConfigEntity chosen = chooseModelByAgent(boundRoles).orElse(null);
        if (chosen == null) {
            // 兜底口径与 ModelRouter 的回落链一致（RouteService.platformDefault）：默认优先，
            // 否则取第一个 active 平台模型；排除用户自建模型。
            // ⚠️ 这里**不再要求 model_config 里存在 is_default=1 的行**——原先用
            // findDefaultActiveLlm() 兜底，管理面漏设「默认」即返 null，调用方拿到 error、
            // content 为空，表现为「骨架生成失败（OUTLINE_UNPARSEABLE：响应为空）」，
            // 界面上完全看不出是模型没配（2026-10-24 部署实测踩到）。
            // ⚠️ 但**必须限定 category=llm**：本端点是对话/写作调用，落到 embedding/rerank 行
            // 上会直接失败。原先的 findDefaultActiveLlm() 本就带 category='llm'，这一条不能丢。
            log.warn("LLM proxy: no model config for agentId={} boundRoles={}, fallback to platform default",
                    agentId, boundRoles);
            return routeService.platformDefaultConfig(com.openjiuwen.gateway.route.RouteService.CATEGORY_LLM)
                    .orElse(null);
        }
        return chosen;
    }

    /**
     * 按 agentId 绑定的岗位选模型：遍历 boundRoles，找 model_config.roles 含任一岗位的（优先 is_default）。
     *  role/岗位框架侧分配——替代旧 chooseModel(role)（body 自报 role 和岗位不一致匹配不上）。 
     *
     * @param boundRoles 参数 boundRoles。
     * @return 返回智能体对应的结果。
     */
    private Optional<ModelConfigEntity> chooseModelByAgent(List<String> boundRoles) {
        if (boundRoles == null || boundRoles.isEmpty()) {
            return Optional.empty();
        }
        for (String role : boundRoles) {
            List<ModelConfigEntity> candidates = repo.findActiveByRoleContaining(role);
            if (candidates.isEmpty()) {
                continue;
            }
            return Optional.of(candidates.stream().filter(ModelConfigEntity::isDefault).findFirst()
                    .orElse(candidates.get(0)));
        }
        return Optional.empty();
    }

    /**
     * 按 modelId 选模型（子智能体自决）：校验 active + roles 含 agentId 绑定的任一岗位（防越权用别人岗位的模型）。
     *  返回 null 表示不存在/非 active/无权使用。boundRoles 为空时不校验 roles（兼容未绑岗位的调用）。
     *  密钥边界：用户自建模型（userId 非空）仅供属主会话覆盖路径（chooseSessionOverride）使用，
     *  子 Agent 自报 modelId 一律拒绝——防平台流量消费用户的 Key。 
     *
     * @param modelId 模型ID。
     * @param boundRoles 参数 boundRoles。
     * @return 返回ID对应的结果。
     */
    private Optional<ModelConfigEntity> chooseModelById(String modelId, List<String> boundRoles) {
        ModelConfigEntity m = repo.findById(modelId).orElse(null);
        if (m == null || !"active".equals(m.getStatus())) {
            return Optional.empty();
        }
        if (m.getUserId() != null && !m.getUserId().isBlank()) {
            return Optional.empty();
        }
        if (boundRoles != null && !boundRoles.isEmpty()) {
            List<String> roles = parseRolesArr(m.getRoles());
            if (!roles.isEmpty() && boundRoles.stream().noneMatch(roles::contains)) {
                return Optional.empty(); // roles 空=共享，非空须含任一绑定岗位
            }
        }
        return Optional.of(m);
    }

    /**
     * 解析 roles JSON 字符串为 List（空/[] 返回空列表）。 
     *
     * @param rolesJson 参数 rolesJson。
     * @return 返回处理结果。
     */
    @SuppressWarnings("unchecked")
    private List<String> parseRolesArr(String rolesJson) {
        if (rolesJson == null || rolesJson.isBlank() || "[]".equals(rolesJson.trim())) {
            return List.of();
        }
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().readValue(rolesJson, List.class);
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }

    // ===================== SSE 事件装配 =====================

    /**
     * 安全推送 token 事件（emitter 关闭后静默忽略）。 
     *
     * @param emitter 发射器。
     * @param token 令牌。
     */
    private void sendStreamToken(SseEmitter emitter, String token) {
        try {
            emitter.send(SseEmitter.event().name("token").data(Map.of("content", token)));
        } catch (IOException | IllegalStateException ignored) {
            // 边界兜底：SSE emitter 已关闭后 send 失败属正常，静默忽略
        }
    }

    /**
     * 安全推送思考事件（批1 event:thinking，data:{content}——与 token/done/error 并列；emitter 关闭后静默忽略）。 
     *
     * @param emitter 发射器。
     * @param delta 参数 delta。
     */
    private void sendStreamThinking(SseEmitter emitter, String delta) {
        try {
            emitter.send(SseEmitter.event().name("thinking").data(Map.of("content", delta)));
        } catch (IOException | IllegalStateException ignored) {
            // 边界兜底：SSE emitter 已关闭后 send 失败属正常，静默忽略
        }
    }

    /**
     * 安全推送错误事件并结束流。 
     *
     * @param emitter 发射器。
     * @param message 消息。
     */
    private void sendStreamError(SseEmitter emitter, String message) {
        try {
            emitter.send(SseEmitter.event().name("error").data(Map.of("error", message)));
            emitter.complete();
        } catch (IOException | IllegalStateException ignored) {
            // 边界兜底：SSE emitter 已关闭后 send/complete 失败属正常，静默忽略
        }
    }

    /** 选模型业务错误（文案直接返回给调用方，区别于 401 身份错误）。 */
    private static class ModelSelectionException extends Exception {
        ModelSelectionException(String message) {
            super(message);
        }
    }

    private Optional<String> str(Object o) {
        return o == null ? Optional.empty() : Optional.of(String.valueOf(o));
    }
}
