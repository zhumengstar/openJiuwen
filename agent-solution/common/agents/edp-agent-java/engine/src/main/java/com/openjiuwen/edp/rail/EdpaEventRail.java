/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.rail;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.common.exception.ExternalDataError;
import com.openjiuwen.core.common.exception.ExternalServiceError;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.multitenant.TenantKVStoreKeyResolver;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.edp.config.EdpaEventType;
import com.openjiuwen.edp.config.EdpaRedisAccess;
import com.openjiuwen.edp.config.ScriptConstants;
import com.openjiuwen.edp.config.ScriptResolver;
import com.openjiuwen.edp.config.SessionStateStore;
import com.openjiuwen.edp.config.SysScriptsConfig;
import com.openjiuwen.edp.config.ToolConstants;
import com.openjiuwen.edp.enhancer.TodoSessionResolver;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.harness.tools.KvTodoStorage;
import com.openjiuwen.harness.tools.TodoItem;
import com.openjiuwen.harness.tools.TodoStatus;
import com.openjiuwen.harness.tools.TodoStorage;
import com.openjiuwen.spi.store.BaseKVStore;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * EDPAgent 思维链事件发射 Rail。
 *
 * <p>严格按照 {@code EDPA_EventFlow_Design.md} 设计文档实现事件流处理。
 * 设计文档第四章定义了 5 个验收场景（S1~S5），本章为验收标准 + 开发规约 + 测试基线。</p>
 *
 * <p>事件发射职责（对齐设计文档 §7.1 各 Hook 职责表）：</p>
 * <ul>
 *     <li>{@code beforeInvoke}：发射 {@code conversation_start}；<b>不发跨轮 todolist</b>（Rule 9），
 *     只静默初始化 todo 状态追踪。</li>
 *     <li>{@code beforeModelCall}：不发任何事件（think_start 移到 afterModelCall，§7.1）。</li>
 *     <li>{@code afterModelCall}：有 reasoning → {@code think_start → think_chunk → think_end}（每轮一对，严格pair）；
 *         finish_reason=stop 且无 tool_calls → {@code final_answer_start → final_answer_chunk → final_answer_end}。
 *         think_end 在 final_answer_start 之前（Rule 3 / C4）。</li>
 *     <li>{@code beforeToolCall}：业务工具（call_versatile/call_mcp）→ {@code tool_start}；
 *         PLAN_FIRST blocked → 不发。</li>
 *     <li>{@code afterToolCall}：业务工具 → {@code tool_end}；todo_create/todo_modify → 每次 status 变化必发
 *         {@code todolist_start/item×N/end}（逐条，Rule 12）；
 *         位置：todo_end 转移 todolist 在 todo_end 之后（Rule 10），
 *         todo_start 转移 todolist 在 todo_start 之前（Rule 11），
 *         路径切换独立；ask_user 恢复 -> {@code interrupt_end}。</li>
 *     <li>{@code onModelException}：如 think_start unclosed → {@code think_end}；{@code error_event{stage:model}}；
 *         {@code conversation_end}（异常不破坏pair，Rule 8）。</li>
 *     <li>{@code onToolException}：ToolInterruptException → {@code interrupt_start{tool}}（正常中断）；
 *         其他 → 如 tool_start unclosed → {@code tool_end{status:failed}}；{@code error_event{stage:tool}}；
 *         {@code conversation_end}。</li>
 *     <li>{@code afterInvoke}：{@code conversation_end}（如未已关闭）+ 清理会话状态。</li>
 * </ul>
 *
 * <p>优先级 priority=80：低于 TaskPlanningRail(90)，保证 afterToolCall 时读取刷新后的 todo 缓存。
 * 框架排序：数字越大越早执行；80 &lt; 90 表示本 Rail 在 TaskPlanningRail 之后执行。</p>
 *
 * @since 2024-01-01
 *
 */

public class EdpaEventRail extends DeepAgentRail {
    private static final Logger LOGGER = LoggerFactory.getLogger(EdpaEventRail.class);

    /**
     * 中国银联卡号数字模式：以62开头的16-19位连续数字，覆盖所有银联BIN（工行6222/建行6217/农行6228/招行6225等）。
     *
     * @param "(62\\d{14,17} the "(62\\d{14,17} value
     * @return the result
     */
    private static final Pattern BANK_CARD_NUMBER_PATTERN = Pattern.compile("(62\\d{14,17})");

    /** 预编译正则：匹配 "HTTP 5xx" 模式，避免每次调用重新编译 */
    private static final Pattern HTTP_STATUS_PATTERN =
            Pattern.compile("http\\s+(\\d{3})");

    private static final String TOOL_TODO_CREATE = ToolConstants.TODO_CREATE;
    private static final String TOOL_TODO_MODIFY = ToolConstants.TODO_MODIFY;
    private static final String TOOL_CALL_MCP = ToolConstants.CALL_MCP;
    private static final String TOOL_CALL_VERSATILE = ToolConstants.CALL_VERSATILE;
    private static final String TOOL_CALL_SUBAGENT = ToolConstants.CALL_SUBAGENT;
    private static final String TOOL_ASK_USER = ToolConstants.ASK_USER;

    /**
     * 延迟 think 的 extra key：当 LLM 本轮只调用 todo_modify 时，think 延迟到 todo_end 之后发射。
     */
    private static final String KEY_PENDING_THINK = "_edp_pending_think";

    /**
     * 缓存 call_versatile 的 query_intent 参数（供后续 todo_modify 的 todo_start/end 使用，
     * 对齐 Python _last_query_intent）。
     */
    private static final String KEY_LAST_QUERY_INTENT = "_edp_last_query_intent";

    /**
     * 缓存 call_versatile 的 query_description 参数（供 afterToolCall 联合判断话术映射）。
     */
    private static final String KEY_LAST_QUERY_DESCRIPTION = "_edp_last_query_description";

    /**
     * 标记是否需要发射 request_start（conversation_start 后）。
     */
    private static final String KEY_PENDING_REQUEST_START = "_edp_pending_request_start";

    /**
     * 标记是否需要发射 planning_start（有 todo 规划时）。
     */
    private static final String KEY_PENDING_PLANNING_START = "_edp_pending_planning_start";

    /**
     * 阶段标识 extra key
     */
    private static final String KEY_THINK_TURN_COUNT = "_edp_think_turn_count";
    private static final String KEY_JUST_RESUMED = "_edp_just_resumed";

    /**
     * 固定帧配置 key 前缀
     */
    private static final String FK_PREFIX = "scriptconfig.think_chunk_scripts.think_chunk_fixed_scripts.";

    /**
     * 任务列表数据 Redis TTL（秒），与会话结束后数据清理周期一致。
     */
    private static final int TODO_REDIS_TTL_SECONDS = 3600;

    /** 重试退避上限（秒） */
    private static final double RETRY_BACKOFF_CAP = 10.0;

    // ═══════════════════════════════════════════════════
    // 会话状态字段名常量（用于 SessionStateStore 读写）
    // ═══════════════════════════════════════════════════

    private static final String FIELD_LAST_TODOLIST_FP = "lastTodolistFingerprint";
    private static final String FIELD_INTERRUPT_ACTIVE = "interruptActive";
    private static final String FIELD_INTERRUPT_ID = "interruptId";
    private static final String FIELD_THINK_OPEN = "thinkOpen";
    private static final String FIELD_CONVERSATION_CLOSED = "conversationClosed";
    private static final String FIELD_PREV_TODO_STATUS = "prevTodoStatus";
    private static final String FIELD_RESPONSE_TEMPLATE = "responseTemplate";
    private static final String SET_SKIPPED_TOOL_CALL_IDS = "skippedToolCallIds";

    /**
     * 会话状态存储（Redis 优先，降级为本地 ConcurrentHashMap）。
     * 替代原 10 个 ConcurrentHashMap 字段，支持多实例间会话状态共享。
     */
    private final SessionStateStore stateStore;

    /**
     * 持有 DeepAgent 引用，用于在 afterToolCall 中查找 TaskPlanningRail 读取最新 todos 缓存。
     *
     */

    private final DeepAgent deepAgent;

    /**
     * 话术配置（A 面：生命周期事件话术 content）。null 表示不填 content（等价现状，保回归安全）。
     *
     */

    private final SysScriptsConfig scripts;

    /**
     * agent-core TodoStorage（KvTodoStorage，经统一 Redis KV 存储），lazy 创建。
     * 替代原 RedisTodoStore，通过 deepAgent.getKvStore() 获取共享 KV 存储。
     */
    private volatile TodoStorage todoStorage;

    /** LLM 通道 IO 异常最大重试次数（不含首次调用，即最多尝试 maxLlmRetries + 1 次） */
    private final int maxLlmRetries;

    /** 重试退避基础时间（秒），实际延迟 = min(RETRY_BACKOFF_CAP, retryBackoffBase * 2^attempt) */
    private final double retryBackoffBase;

    public EdpaEventRail(DeepAgent deepAgent) {
        this(deepAgent, null, 3, 1.0, null);
    }

    public EdpaEventRail(DeepAgent deepAgent, SysScriptsConfig scripts) {
        this(deepAgent, scripts, 3, 1.0, null);
    }

    public EdpaEventRail(DeepAgent deepAgent, SysScriptsConfig scripts,
                         int maxLlmRetries, double retryBackoffBase) {
        this(deepAgent, scripts, maxLlmRetries, retryBackoffBase, null);
    }

    public EdpaEventRail(DeepAgent deepAgent, SysScriptsConfig scripts,
                         int maxLlmRetries, double retryBackoffBase, String instanceName) {
        this.deepAgent = deepAgent;
        this.scripts = scripts;
        this.maxLlmRetries = maxLlmRetries;
        this.retryBackoffBase = retryBackoffBase;
        this.stateStore = new SessionStateStore(instanceName);
    }

    @Override
    /**
     * Priority.
     *
     * @return the result
     */
    public int priority() {
        return 80;
    }

    // ═══════════════════════════════════════════════════
    // Hook 实现（对齐设计文档 §7.1 各 Hook 职责表）
    // ═══════════════════════════════════════════════════

    /**
     * beforeInvoke：发射 conversation_start；不发跨轮 todolist（Rule 9）。
     *
     * <p>设计文档 v1.1 Rule 9：conversation_start 时不再立即重放 todolist。
     * 前端跨轮自行持久化状态。本方法只静默初始化 todo 状态追踪（指纹 + prevTodoStatus），
     * 供 afterToolCall 检测状态转移，但不发任何事件。</p>
     *
     * @param ctx the ctx value
     */
    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        String sid = sessionId(ctx);
        EdpaInvocationEventState invocation = EdpaInvocationEventState.begin(ctx, stateStore);
        stateStore.removeField(sid, FIELD_CONVERSATION_CLOSED);
        stateStore.removeField(sid, FIELD_RESPONSE_TEMPLATE);

        // A2A 续传检测：call_versatile 的 ToolInterruptException 触发 Orchestrator A2A sync call，
        // 框架在新 invoke 中续传 ReAct 循环。跳过 conversation_start/request_start，
        // 保持同一用户请求内的 conversation 边界不被打断。
        if (invocation.resumed) {
            LOGGER.info("[EDPA-DIAG] beforeInvoke sid={} -> A2A resume, skip conversation_start", sid);
            initTodoStateSilent(ctx, sid);
            return;
        }

        // Closed delegate checkpoints were checked against authoritative call state at entry.

        LOGGER.info(
                "[EDPA-DIAG] beforeInvoke sid={}, todosAtStart={} -> emit conversation_start "
                        + "(no cross-round todolist, Rule 9)",
                sid, diagTodosSummary(ctx));
        emit(ctx, EdpaEventType.CONVERSATION_START, Map.of());
        initTodoStateSilent(ctx, sid);

        // 发射 request_start（通过 INTERRUPT_START，interrupt_id="response_template"）
        String requestStartContent = ScriptResolver.requestStart(scripts);
        if (requestStartContent != null && !requestStartContent.isBlank()) {
            String interruptId = "response_template";
            LOGGER.info("[EDPA-DIAG] beforeInvoke sid={} -> emit interrupt_start for request_start", sid);
            emit(ctx, EdpaEventType.INTERRUPT_START,
                    Map.of("tool", "", "content", requestStartContent, "interrupt_id", interruptId));
        }
        // ★ 注意：planning_start 的标记不在这里设置
        // planning_start 只在检测到规划行为时发送（Rule 13）：
        // 1. afterModelCall 中 LLM 返回 todo_create
        // 2. beforeToolCall 中 PLAN_FIRST blocked
    }

    /**
     * beforeModelCall：不发任何事件（think_start 移到 afterModelCall，§7.1）。
     *
     * <p>设计文档 §7.1 明确：beforeModelCall 不发任何事件。think_start/think_chunk/think_end
     * 全部在 afterModelCall 中根据 LLM 返回的 reasoning_content 决定是否发射（§7.2）。</p>
     *
     * @param ctx the ctx value
     */
    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        // 不发任何事件（设计文档 §7.1）
        // ★ 缓存用户原始 query 文本（供 afterModelCall 的 think_chunk query_patterns 匹配使用）
        if (ctx.getInputs() instanceof ModelCallInputs inputs) {
            List<?> messages = inputs.getMessages();
            String text = findLastUserMessageText(messages).orElse(null);
            if (text != null) {
                // ★ 检测新用户请求：与上次缓存的 _edp_user_input 不同时，重置 turnCount
                // 对齐 Python is_first_thinking_round：每次新用户请求入口时为 True（turnCount=0 → planning）
                Object prevInput = ctx.getExtra().get("_edp_user_input");
                if (prevInput instanceof String prev && !prev.equals(text)) {
                    ctx.getExtra().put(KEY_THINK_TURN_COUNT, 0);
                    LOGGER.info("[EDPA-DIAG] new user input detected, reset think_turn_count to 0 (prev={}, new={})",
                            abbreviate(prev, 30), abbreviate(text, 30));
                }
                ctx.getExtra().put("_edp_user_input", text);
            }
        }
    }

    /**
     * afterModelCall：有 think 内容 → think_start → think_chunk → think_end（每轮一对）；
     * finish_reason=stop 且无 tool_calls → final_answer 对。
     *
     * <p>think_chunk 内容：优先 reasoning_content（推理模型），无则取 content（非推理模型回退）。
     * 每轮 LLM 调用发一对 think_start/think_end，严格pair。</p>
     *
     * @param ctx the ctx value
     */
    @Override
    public void afterModelCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ModelCallInputs inputs)) {
            return;
        }
        diagModelResponse(ctx, inputs);
        String sid = sessionId(ctx);
        Object response = inputs.getResponse();
        if (!(response instanceof AssistantMessage msg)) {
            return;
        }

        String reasoning = msg.getReasoningContent();
        String content = safe(msg.getContentAsString());

        // think_chunk 内容：优先 reasoning_content（推理模型），无则取 content（非推理模型回退）。
        // reasoning 仅为标点占位（如 "." / "。"）时视为无数据，回退到 content（LLM 实际输出）。
        String thinkContent = (reasoning != null && reasoning.strip().length() > 1) ? reasoning : content;

        // ★ Rule 13：检测 LLM 返回了 todo_create（主动规划）→ mark emit planning_start
        if (msg.getToolCalls() != null) {
            for (ToolCall tc : msg.getToolCalls()) {
                if (TOOL_TODO_CREATE.equals(tc.getName())) {
                    ctx.getExtra().put(KEY_PENDING_PLANNING_START, true);
                    LOGGER.info("[EDPA-DIAG] afterModelCall sid={} -> detected todo_create, "
                            + "mark emit planning_start", sid);
                    break;
                }
            }
        }

        // ★ 调整顺序：planning_start → think → todolist（用户要求）
        // ① 先发射 planning_start（如果有标记）
        Object pendingPlanningObj = ctx.getExtra().get(KEY_PENDING_PLANNING_START);
        Boolean pendingPlanning = pendingPlanningObj instanceof Boolean b ? b : null;
        if (pendingPlanning != null && pendingPlanning) {
            String planningStartContent = ScriptResolver.planningStart(scripts);
            if (planningStartContent != null && !planningStartContent.isBlank()) {
                String interruptId = "response_template";
                LOGGER.info("[EDPA-DIAG] afterModelCall sid={} -> emit planning_start BEFORE think", sid);
                emit(ctx, EdpaEventType.INTERRUPT_START,
                        Map.of("tool", "", "content", planningStartContent, "interrupt_id", interruptId));
            }
            ctx.getExtra().remove(KEY_PENDING_PLANNING_START);
        }

        // ② 发 think 对（每轮 LLM 一对，严格pair，Rule 2）
        // 如果本轮 LLM 只调用 todo_modify（无业务工具），延迟 think 到 afterToolCall 的 todo_end 之后发射，
        // 使事件流为 tool_end → todo_end → think → todolist（而非 tool_end → think → todo_end → todolist）。
        if (isOnlyTodoModify(msg)) {
            ctx.getExtra().put(KEY_PENDING_THINK, thinkContent);
            LOGGER.info("[EDPA-DIAG] afterModelCall sid={} -> delay think (onlyTodoModify)", sid);
        } else {
            emitThinkPair(ctx, sid, thinkContent);
        }

        // ② finish_reason=stop 且无 tool_calls → 发 final_answer 对
        if (isFinalAnswer(msg)) {
            emit(ctx, EdpaEventType.FINAL_ANSWER_START, Map.of());
            emit(ctx, EdpaEventType.FINAL_ANSWER_CHUNK, Map.of("content", content));
            emit(ctx, EdpaEventType.FINAL_ANSWER_END, Map.of());
        }
        // ③ 有 tool_calls → 不发 final_answer，由后续 beforeToolCall/afterToolCall 处理
    }

    /**
     * beforeToolCall：业务工具（call_versatile/call_mcp）发射 tool_start。
     *
     * <p>设计文档 §7.1 + Rule 6：仅业务工具发 tool_start。
     * todo_create / todo_modify / ask_user / read_file 不发 tool_start。
     * PLAN_FIRST blocked（_plan_first_block=true）时不发 tool_start，记录 id 供 afterToolCall 跳过 tool_end。</p>
     *
     * @param ctx the ctx value
     */
    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }
        String toolName = inputs.getToolName();
        if (!isBusinessTool(toolName)) {
            return;
        }
        if (EdpaInvocationEventState.blocked(ctx) && !EdpaInvocationEventState.wasHandled(ctx)) {
            return;
        }
        String sid = sessionId(ctx);

        // PLAN_FIRST 真blocked（EdpaTodoRail 未规划 todo 时blocked，工具未执行）→ 不发 tool_start；
        // 标记需要发射 planning_start（在 afterModelCall 中发射）
        if (Boolean.TRUE.equals(ctx.getExtra().get(ScriptConstants.KEY_PLAN_FIRST_BLOCK))) {
            ctx.getExtra().put(KEY_PENDING_PLANNING_START, true);
            LOGGER.info("[EDPA-DIAG] beforeToolCall tool={} PLAN_FIRST_BLOCK -> mark emit planning_start", toolName);
            ToolCall tc = (ToolCall.class.cast(inputs.getToolCall()));
            if (tc != null && tc.getId() != null) {
                stateStore.addToSet(sid, SET_SKIPPED_TOOL_CALL_IDS, tc.getId());
            }
            return;
        }

        // 中断接管型（_skip_tool=true 但非 PLAN_FIRST）或真实执行：工具已执行/将执行 → 发 tool_start
        String mode = Boolean.TRUE.equals(ctx.getExtra().get(ScriptConstants.KEY_SKIP_TOOL))
                ? "interrupt-handled"
                : "real-exec";

        // 恢复已取得当前调用的占用权，沿用首轮 start。
        var resumeAttempt = EdpaInvocationEventState.attempt(ctx).orElse(null);
        if (resumeAttempt != null && resumeAttempt.claimId() != null) {
            // 仍需缓存 query_intent/query_description 供 afterToolCall 解析 tool_end 话术
            cacheQueryParams(ctx, inputs, toolName);
            LOGGER.info("[EDPA-DIAG] beforeToolCall tool={} delegate resume claimed -> skip "
                    + "(already emitted by handleToolInterrupt)", toolName);
            return;
        }

        // 缓存 query_intent 和 query_description（供 afterToolCall 联合判断话术）
        String queryIntent = cacheQueryParams(ctx, inputs, toolName);

        // 解析 tool_start 话术内容
        String description = getQueryDescription(ctx, inputs);
        String toolStartContent = resolveToolStartContent(description, toolName, queryIntent);

        LOGGER.info(
                "[EDPA-DIAG] beforeToolCall tool={} mode={} queryIntent={} "
                        + "-> emit tool_start content={}",
                toolName, mode, queryIntent, toolStartContent);
        EdpaInvocationEventState invocation = invocation(ctx);
        if (!ctx.hasForceFinishRequest()
                && invocation.open(ctx, inputs, queryIntent, description, false)) {
            emit(ctx, EdpaEventType.TOOL_START, Map.of("tool", toolName, "content", toolStartContent));
        }
    }

    /**
     * 缓存 call_versatile/call_mcp 的 query_intent 和 query_description 参数。
     *
     * @param ctx 回调上下文
     * @param inputs 工具调用输入
     * @param toolName 工具名称
     * @return query_intent 值（无则返回空串）
     */
    private String cacheQueryParams(AgentCallbackContext ctx, ToolCallInputs inputs, String toolName) {
        String queryIntent = "";
        if (isA2aDelegateTool(toolName) || TOOL_CALL_MCP.equals(toolName)) {
            Map<String, Object> args = normalizeToolArgs(inputs.getToolArgs());
            queryIntent = String.valueOf(args.getOrDefault("query_intent", ""));
            if (!queryIntent.isBlank() && !"null".equals(queryIntent)) {
                ctx.getExtra().put(KEY_LAST_QUERY_INTENT, queryIntent);
                LOGGER.info("[EDPA-DIAG] beforeToolCall tool={} cached query_intent={}", toolName, queryIntent);
            }
            ctx.getExtra().put(KEY_LAST_QUERY_DESCRIPTION, getQueryDescription(ctx, inputs));
        }
        return queryIntent;
    }

    /**
     * 获取工具参数中的 query_description 值。
     *
     * @param ctx 当前调用上下文
     * @param inputs 工具调用输入
     * @return query_description 字符串值，无则返回空串
     */
    private String getQueryDescription(AgentCallbackContext ctx, ToolCallInputs inputs) {
        Optional<String> effective = VersatileDelegateRail.eventQueryDescription(ctx, inputs);
        if (effective.isPresent()) {
            return effective.orElseThrow();
        }
        Map<String, Object> args = normalizeToolArgs(inputs.getToolArgs());
        Object qd = args.get("query_description");
        return qd != null ? String.valueOf(qd) : "";
    }

    /**
     * 解析 tool_start 话术内容。
     * 优先级: intent 下首个关键词话术 > intent 默认话术 > general_scripts.tool_start。
     *
     * @param description 本调用生效的描述，仅用于匹配配置
     * @param toolName 工具名称
     * @param queryIntent 已缓存的 query_intent
     * @return tool_start 话术内容
     */
    private String resolveToolStartContent(String description, String toolName, String queryIntent) {
        String matched = ScriptResolver.resolveToolStartByIntent(scripts, queryIntent, description, toolName)
                .orElse(null);
        if (matched != null && !matched.isBlank()) {
            return matched;
        }
        return ScriptResolver.resolve(scripts, EdpaEventType.TOOL_START.wireName(),
                Map.of("tool_name", safe(toolName)));
    }

    /**
     * afterToolCall：业务工具发射 tool_end；ask_user 中断恢复发射 interrupt_end；
     * todo_create/todo_modify 后发射 todolist + todo_start/todo_end。
     *
     * <p>设计文档 §7.1 + §7.3 + Rule 4/5/6/7：</p>
     * <ul>
     *     <li>业务工具 → tool_end{tool, data}（Rule 6）</li>
     *     <li>ask_user 恢复（_skip_tool=true 且 interruptActive）→ interrupt_end{tool}（Rule 7）</li>
     *     <li>todo_create/todo_modify -> todolist_start/item/end（指纹变化时）
     *     + todo_start/todo_end（基于状态转移，§7.3）</li>
     * </ul>
     *
     * @param ctx the ctx value
     */
    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }
        String toolName = inputs.getToolName();
        String sid = sessionId(ctx);

        // 业务工具完成 → tool_end
        if (isBusinessTool(toolName)) {
            try {
                emitBusinessToolEnd(ctx, inputs, toolName, sid);
            } finally {
                if (ctx.getException() != null && EdpaInvocationEventState.wasHandled(ctx)) {
                    ctx.getExtra().remove(ScriptConstants.KEY_SKIP_TOOL);
                }
            }
            // 快照 KEY_RESPONSE_TEMPLATE 到类级 map，防止 ReAct 下次迭代 extra map 重建后丢失
            Object rt = ctx.getExtra().get(ScriptConstants.KEY_RESPONSE_TEMPLATE);
            if (rt != null && !String.valueOf(rt).isBlank()) {
                stateStore.putString(sid, FIELD_RESPONSE_TEMPLATE, String.valueOf(rt));
            }
            return;
        }

        // ask_user 中断恢复：检测 _skip_tool 标记 + interruptActive pair
        if (TOOL_ASK_USER.equals(toolName) && Boolean.TRUE.equals(ctx.getExtra().get(ScriptConstants.KEY_SKIP_TOOL))) {
            handleAskUserResume(ctx, toolName, sid);
            return;
        }

        // Task management events (todo_create/todo_modify)
        if (TOOL_TODO_CREATE.equals(toolName) || TOOL_TODO_MODIFY.equals(toolName)) {
            LOGGER.info("[EDPA-DIAG] afterToolCall todo tool={} -> emitTodoEvents", toolName);
            emitTodoEvents(ctx);
        }

        // 兜底：如果 think 被延迟但仍未发射（todo 状态无变化时 emitTodoEvents 内部不会触发），在此补发
        emitPendingThinkIfNeeded(ctx);
    }

    private void emitBusinessToolEnd(AgentCallbackContext ctx, ToolCallInputs inputs, String toolName, String sid) {
        ToolCall tc = (ToolCall.class.cast(inputs.getToolCall()));
        if (tc != null && tc.getId() != null && stateStore.removeFromSet(sid, SET_SKIPPED_TOOL_CALL_IDS, tc.getId())) {
            LOGGER.info("[EDPA-DIAG] afterToolCall tool={} Skip (PLAN_FIRST blocked, skip tool_end)", toolName);
            return;
        }
        // A2A 续传 Round 1（interrupt 阶段）跳过 tool_end，由 resume 阶段正常发射
        if (findToolInterrupt(ctx.getException()).isPresent()) {
            LOGGER.info("[EDPA-DIAG] afterToolCall tool={} Skip (A2A resume pending, tool_end deferred)", toolName);
            return;
        }
        if (ctx.getException() != null) {
            handleGeneralToolError(ctx, sid, ctx.getException());
        }
        var attempt = EdpaInvocationEventState.attempt(ctx).orElse(null);
        if (attempt != null) {
            ctx.getExtra().put(KEY_LAST_QUERY_INTENT, attempt.state().queryIntent());
            ctx.getExtra().put(KEY_LAST_QUERY_DESCRIPTION, attempt.state().queryDescription());
        }
        if (!invocation(ctx).close(ctx)) {
            return;
        }
        Object toolResult = ctx.getException() == null ? inputs.getToolResult() : Map.of();
        if (ctx.getException() != null) {
            ctx.getExtra().remove(ScriptConstants.KEY_UI_NOTICE);
        }
        String[] uiNotice = resolveUiNotice(ctx, toolResult);
        String uiNoticeEvent = uiNotice[0];
        String uiNoticeText = uiNotice[1];

        resolveAndEmitToolEndContent(ctx, new ToolEndParams(toolName, sid, toolResult, uiNoticeEvent, uiNoticeText));
        emitInterruptEndForResume(ctx, toolName, sid);
    }

    /**
     * tool_end 解析所需参数封装，避免方法参数超过 5 个（G.MET.01）。
     */
    private record ToolEndParams(String toolName, String sid, Object toolResult,
            String uiNoticeEvent, String uiNoticeText) {
    }

    /**
     * 解析并发射 tool_end 话术内容。
     *
     * @param ctx 回调上下文
     * @param params tool_end 解析参数封装
     */
    private void resolveAndEmitToolEndContent(AgentCallbackContext ctx, ToolEndParams params) {
        String qi = String.valueOf(ctx.getExtra().getOrDefault(KEY_LAST_QUERY_INTENT, ""));
        String qdCached = String.valueOf(ctx.getExtra().getOrDefault(KEY_LAST_QUERY_DESCRIPTION, ""));
        String configuredEnd = ScriptResolver.resolveToolEndByIntent(scripts, qi, qdCached, params.toolName())
                .orElse(null);
        String toolEndContent = params.uiNoticeText() != null && !params.uiNoticeText().isBlank()
                ? params.uiNoticeText() : configuredEnd != null ? configuredEnd
                : resolveToolEndContent(qi, params.toolName(), null);

        boolean skipToolEndForInterrupt = "interrupt_start".equals(params.uiNoticeEvent())
                || stateStore.getBoolean(params.sid(), FIELD_INTERRUPT_ACTIVE, false);
        if (!skipToolEndForInterrupt) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("tool", params.toolName());
            payload.put("data", params.toolResult() != null ? params.toolResult() : "");
            payload.put("content", toolEndContent);
            LOGGER.info(
                    "[EDPA-DIAG] afterToolCall tool={} queryIntent={} "
                            + "uiNoticeText={} -> emit tool_end content={}",
                    params.toolName(), qi,
                    params.uiNoticeText() != null ? "SET" : "null", toolEndContent);
            emit(ctx, EdpaEventType.TOOL_END, payload);
        } else {
            LOGGER.info(
                    "[EDPA-DIAG] afterToolCall tool={} uiNoticeEvent=interrupt_start "
                            + "-> skip tool_end (handled by exit interrupt)",
                    params.toolName());
        }
        if ("todo_end".equals(params.uiNoticeEvent())) {
            emit(ctx, EdpaEventType.TODO_END,
                    Map.of("content", params.uiNoticeText(), "status", "done"));
        }
    }

    /**
     * call_versatile 中断恢复后发 interrupt_end，清除 interruptActive。
     *
     * @param ctx 回调上下文
     * @param toolName 工具名称
     * @param sid 会话 ID
     */
    private void emitInterruptEndForResume(AgentCallbackContext ctx, String toolName, String sid) {
        if (!isA2aDelegateTool(toolName) || !stateStore.getBoolean(sid, FIELD_INTERRUPT_ACTIVE, false)) {
            return;
        }
        String interruptId = stateStore.getString(sid, FIELD_INTERRUPT_ID, null);
        stateStore.removeField(sid, FIELD_INTERRUPT_ID);
        LOGGER.info(
                "[EDPA-DIAG] afterToolCall tool=call_versatile interrupt active "
                        + "-> emit interrupt_end(interrupt_id={})",
                interruptId);
        Map<String, Object> endPayload = new LinkedHashMap<>();
        endPayload.put("tool", toolName);
        endPayload.put("interrupt_id", interruptId != null ? interruptId : "");
        emit(ctx, EdpaEventType.INTERRUPT_END, endPayload);
        stateStore.removeField(sid, FIELD_INTERRUPT_ACTIVE);
        ctx.getExtra().put(KEY_JUST_RESUMED, true);
    }

    private String[] resolveUiNotice(AgentCallbackContext ctx, Object toolResult) {
        if (!(toolResult instanceof Map<?, ?> resultMap)) {
            return emptyUiNotice();
        }
        Object uiNoticeObj = resultMap.get("ui_notice");

        // 兼容 VersatileRail 归一化后写入 extra 的场景
        if (uiNoticeObj == null) {
            Object extraNotice = ctx.getExtra().get(ScriptConstants.KEY_UI_NOTICE);
            if (extraNotice instanceof Map<?, ?> em) {
                uiNoticeObj = em;
                ctx.getExtra().remove(ScriptConstants.KEY_UI_NOTICE);
            }
        }
        if (!(uiNoticeObj instanceof Map<?, ?> uiNotice)) {
            return emptyUiNotice();
        }
        Object eventObj = uiNotice.get("event");
        Object keyObj = uiNotice.get("key");
        if (eventObj == null || keyObj == null) {
            return emptyUiNotice();
        }
        String noticeEvent = String.valueOf(eventObj).trim();
        String noticeKey = String.valueOf(keyObj).trim();
        if (noticeEvent.isEmpty() || noticeKey.isEmpty() || scripts == null) {
            return emptyUiNotice();
        }
        String noticeText = scripts.getTemplate(noticeKey).orElse(null);
        if (noticeText == null || noticeText.isBlank()) {
            return emptyUiNotice();
        }
        if ("interrupt_start".equals(noticeEvent)) {
            // 中断话术：走 response_template 机制，由 afterInvoke 发射
            // 保留 noticeEvent 供 emitBusinessToolEnd 的 skipToolEndForInterrupt 判断，
            // text 置 null（已存入 response_template，无需重复传递给 tool_end content）
            ctx.getExtra().put(ScriptConstants.KEY_RESPONSE_TEMPLATE, noticeText);
            LOGGER.info("[EDPA-DIAG] ui_notice interrupt_start: key={}, text={}", noticeKey,
                    noticeText);
            return new String[] {noticeEvent, ""};
        }
        // 非中断话术（tool_end/todo_end）：uiNoticeText 会被后续优先级逻辑使用
        LOGGER.info("[EDPA-DIAG] ui_notice {}: key={}, text={}", noticeEvent, noticeKey, noticeText);
        return new String[] {noticeEvent, noticeText};
    }

    private String[] emptyUiNotice() {
        return new String[2];
    }

    private String resolveToolEndContent(String qi, String toolName, String uiNoticeText) {
        if (uiNoticeText != null && !uiNoticeText.isBlank()) {
            return uiNoticeText;
        }
        // 优先2: query_intent_tool_text[intent].tool_end
        String matched = ScriptResolver.resolveToolEndByIntent(scripts, qi, toolName).orElse(null);
        if (matched != null && !matched.isBlank()) {
            return matched;
        }
        // 兜底: general_scripts.tool_end
        return ScriptResolver.resolve(scripts, EdpaEventType.TOOL_END.wireName(),
                Map.of("tool_name", safe(toolName)));
    }

    private void handleAskUserResume(AgentCallbackContext ctx, String toolName, String sid) {
        if (!stateStore.getBoolean(sid, FIELD_INTERRUPT_ACTIVE, false)) {
            return;
        }
        String interruptId = stateStore.getString(sid, FIELD_INTERRUPT_ID, null);
        stateStore.removeField(sid, FIELD_INTERRUPT_ID);
        LOGGER.info("[EDPA-DIAG] afterToolCall tool={} interrupt resume -> emit interrupt_end(interrupt_id={})",
                toolName, interruptId);
        Map<String, Object> endPayload = new java.util.LinkedHashMap<>();
        endPayload.put("tool", toolName);
        endPayload.put("interrupt_id", interruptId != null ? interruptId : "");
        emit(ctx, EdpaEventType.INTERRUPT_END, endPayload);
        stateStore.removeField(sid, FIELD_INTERRUPT_ACTIVE);

        // 标记刚刚恢复（供 afterModelCall 选择 resuming 话术，对齐 Python is_resuming）
        ctx.getExtra().put(KEY_JUST_RESUMED, true);
    }

    private void emitPendingThinkIfNeeded(AgentCallbackContext ctx) {
        Object pendingThink = ctx.getExtra().get(KEY_PENDING_THINK);
        if (pendingThink == null) {
            return;
        }
        String pendingSid = sessionId(ctx);
        String thinkContent = String.valueOf(pendingThink);
        emitThinkPair(ctx, pendingSid, thinkContent);
        ctx.getExtra().remove(KEY_PENDING_THINK);
        LOGGER.info("[EDPA-DIAG] afterToolCall sid={} -> emit delayed think (fallback)", pendingSid);
    }

    /**
     * onModelException：关闭unclosed的 think_start（保 Rule 2）
     * + error_event{stage:model} + conversation_end（保 Rule 1）。
     *
     * <p>设计文档 Rule 8：异常不破坏pair。所有已打开的 start 必须先发对应 end 关闭，
     * 再发 error_event，最后 conversation_end。像关括号一样从内到外依次关闭。</p>
     *
     * @param ctx the ctx value
     */
    @Override
    public void onModelException(AgentCallbackContext ctx) {
        String sid = sessionId(ctx);
        int attempt = ctx.getRetryAttempt();
        Exception ex = ctx.getException();

        // 可重试异常判断 + requestRetry 调用
        String errorType = classifyModelError(ex);
        if (isRetryableErrorType(errorType) && attempt < maxLlmRetries) {
            double delay = Math.min(RETRY_BACKOFF_CAP, retryBackoffBase * Math.pow(2.0, attempt));
            LOGGER.warn("[EDPA-RETRY] Retrying transient LLM failure: attempt={}, "
                    + "delaySeconds={}, errorType={}, msg={}",
                    attempt + 1, delay, errorType,
                    ex == null ? "null" : truncate(String.valueOf(ex.getMessage()), 200));
            ctx.requestRetry(delay);
            return;
        }

        // 重试耗尽或不可重试异常：关闭 unclosed think_start
        if (stateStore.getBoolean(sid, FIELD_THINK_OPEN, false)) {
            LOGGER.info("[EDPA-DIAG] onModelException sid={} -> emit think_end (close unclosed think_start)", sid);
            emit(ctx, EdpaEventType.THINK_END, Map.of());
            stateStore.putBoolean(sid, FIELD_THINK_OPEN, false);
        }
        LOGGER.error("[EDPA-DIAG] onModelException -> emit error_event(stage=model, error_type={}), type={}, msg={}",
                errorType, ex == null ? "null" : ex.getClass().getName(),
                ex == null ? "null" : truncate(String.valueOf(ex.getMessage()), 200));
        if (isRetryableErrorType(errorType)) {
            LOGGER.error("[EDPA-RETRY] LLM retry exhausted after {} attempts, error_type={}",
                    attempt + 1, errorType);
        }
        emit(ctx, EdpaEventType.ERROR_EVENT,
                Map.of("stage", "model", "error_type", errorType, "content", errorContent(errorType)));
        emitConversationEnd(ctx, sid);
    }

    /**
     * onToolException：ToolInterruptException → interrupt_start（正常中断）；
     * 其他异常 → tool_end{status:failed}（如unclosed）+ error_event{stage:tool} + conversation_end。
     *
     * <p>设计文档 Rule 7 + Rule 8：</p>
     * <ul>
     *     <li>ToolInterruptException 是正常中断机制（如 ask_user 触发中断等待用户输入），
     *         不应作为 error_event。发射 interrupt_start 表示"中断等待用户输入"。
     *         interrupt_start 在本轮末（conversation_end 前），interrupt_end 在下轮首（conversation_start 后）。</li>
     *     <li>其他工具异常：如 tool_start 已发unclosed → emit tool_end{status:failed}（保 Rule 6）；
     *         emit error_event{stage:tool}；emit conversation_end（保 Rule 1）。</li>
     * </ul>
     *
     * @param ctx the ctx value
     */
    @Override
    public void onToolException(AgentCallbackContext ctx) {
        String sid = sessionId(ctx);
        Exception exception = ctx.getException();
        LOGGER.info("[EDPA-DIAG] onToolException exception type={}",
                exception == null ? "null" : exception.getClass().getName());

        // ToolInterruptException 是正常中断机制（如 ask_user），不应作为 error_event
        // 框架可能将 ToolInterruptException 包装在 RuntimeException 中
        // （"Error invoking rail callback: beforeToolCall"），
        // 需要递归检查 cause 链找到被包装的 ToolInterruptException。
        Optional<ToolInterruptException> interrupt = findToolInterrupt(exception);
        if (interrupt.isPresent()) {
            ToolInterruptException tie = interrupt.orElseThrow();
            String name = ctx.getInputs() instanceof ToolCallInputs inputs ? inputs.getToolName() : "";
            boolean delegated = isA2aDelegateTool(name) && tie.getRequest() != null
                    && tie.getRequest().getExtraFields() != null
                    && "a2a_delegate".equals(tie.getRequest().getExtraFields().get("_interrupt_kind"));
            if (!TOOL_ASK_USER.equals(name) && !delegated) {
                return;
            }
            String interruptId = java.util.UUID.randomUUID().toString();
            stateStore.putString(sid, FIELD_INTERRUPT_ID, interruptId);
            handleToolInterrupt(ctx, tie, sid, interruptId);
            return; // 正常中断，不发 error_event，conversation_end 由 afterInvoke 发射
        }

        if (EdpaInvocationEventState.wasHandled(ctx) && EdpaInvocationEventState.attempt(ctx).isEmpty()
                && ctx.getInputs() instanceof ToolCallInputs inputs && isBusinessTool(inputs.getToolName())) {
            beforeToolCall(ctx);
        }
        handleGeneralToolError(ctx, sid, exception);
    }

    private void handleToolInterrupt(AgentCallbackContext ctx, ToolInterruptException tie,
            String sid, String interruptId) {
        String toolName = "";
        String content;
        if (ctx.getInputs() instanceof ToolCallInputs inputs) {
            toolName = inputs.getToolName();
            // F3-fix：ask_user 话术在 onToolException 解析（异常处理回调必触发；
            // beforeToolCall(80) 被 AskUserTemplateRail(85) 抛异常中断、不可达）。
            if (TOOL_ASK_USER.equals(toolName)) {
                ScriptResolver.resolveAskUser(scripts, inputs.getToolArgs(), ctx.getExtra());
            }
        }
        // UC-C02: interrupt_source 开关控制追问内容来源
        // 对齐 Python ask_user_rail.py L172-180: 未命中脚本时放行 LLM question
        String interruptSource = scripts != null ? scripts.getInterruptSource() : "script";
        // 优先级1: VersatileDelegateRail 构造的 a2a_delegate 中断的 message（远端 versatile-agent 期望的 JSON）
        String versatileMessage = "";
        if (tie.getRequest() != null && tie.getRequest().getMessage() != null) {
            versatileMessage = tie.getRequest().getMessage();
        }
        Object rt = ctx.getExtra().get(ScriptConstants.KEY_RESPONSE_TEMPLATE);
        if (!versatileMessage.isBlank()) {
            // Versatile adapter 返回的中断提示文本
            content = versatileMessage;
        } else if (rt != null && !String.valueOf(rt).isBlank()) {
            // 脚本话术命中（response_template 已解析）
            content = String.valueOf(rt);
        } else {
            // 未命中脚本：用 LLM question 兜底（不丢弃），缺则用 interrupt_start 配置
            String llmQuestion = extractAskUserQuestion(ctx);
            content = llmQuestion.isBlank() ? ScriptResolver.interruptStart(scripts) : llmQuestion;
        }
        // a2a_delegate 中断（call_versatile / call_subagent）不发射 interrupt_start 事件，也不置位 interruptActive
        // 避免 interruptActive 泄漏导致后续 tool_end 被误跳过和孤儿 interrupt_end。
        // 仅缓存参数和标记 A2A 续传，tool_start/tool_end 由 resume 阶段的 beforeToolCall/afterToolCall 发射。
        if (isA2aDelegateTool(toolName)) {
            handleCallVersatileInterrupt(ctx, sid, toolName);
            return;
        }
        // 只对真正会发 interrupt_start 的工具（ask_user 等）置位 interruptActive
        stateStore.putBoolean(sid, FIELD_INTERRUPT_ACTIVE, true);
        LOGGER.info(
                "[EDPA-DIAG] onToolException ToolInterruptException -> emit interrupt_start"
                        + "(tool={}, interrupt_id={}, source={})",
                toolName, interruptId, interruptSource);
        emit(ctx, EdpaEventType.INTERRUPT_START,
                Map.of("tool", toolName, "content", content, "interrupt_id", interruptId));
    }

    /**
     * 处理 call_versatile 的 ToolInterruptException：补发 tool_start，标记 A2A 续传。
     * beforeToolCall(80) 被 VersatileDelegateRail(85) 的 ToolInterruptException 跳过，需在此补发。
     * 调用状态保留到恢复轮，防止重复发射。
     *
     * @param ctx 回调上下文
     * @param sid 会话 ID
     * @param toolName 工具名称
     */
    private void handleCallVersatileInterrupt(AgentCallbackContext ctx, String sid, String toolName) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }
        String queryIntent = cacheQueryParams(ctx, inputs, toolName);
        String description = getQueryDescription(ctx, inputs);
        String toolStartContent = resolveToolStartContent(description, toolName, queryIntent);
        if (invocation(ctx).open(ctx, inputs, queryIntent, description, true)) {
            emit(ctx, EdpaEventType.TOOL_START, Map.of("tool", toolName, "content", toolStartContent));
        }
        LOGGER.info("[EDPA-DIAG] handleToolInterrupt call_versatile -> emit tool_start "
                + "(query_intent={}, content={})", queryIntent,
                toolStartContent);
    }

    private void handleGeneralToolError(AgentCallbackContext ctx, String sid, Exception exception) {
        String callId = ctx.getInputs() instanceof ToolCallInputs inputs
                && (ToolCall.class.cast(inputs.getToolCall())) != null
                ? (ToolCall.class.cast(inputs.getToolCall())).getId() : "unknown";
        invocation(ctx).failures.put(String.valueOf(callId) + ":" + ctx.getRetryAttempt(),
                classifyToolError(exception));
    }

    private EdpaInvocationEventState invocation(AgentCallbackContext ctx) {
        return EdpaInvocationEventState.get(ctx).orElseGet(() -> EdpaInvocationEventState.begin(ctx, stateStore));
    }

    private static Optional<ToolInterruptException> findToolInterrupt(Throwable exception) {
        java.util.Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (Throwable cause = exception; cause != null && seen.add(cause); cause = cause.getCause()) {
            if (cause instanceof ToolInterruptException interrupt) {
                return Optional.of(interrupt);
            }
        }
        return Optional.empty();
    }

    /**
     * afterInvoke：发射 conversation_end（如未已关闭）+ 清理本轮会话状态。
     *
     * <p>设计文档 §7.1：请求结束发射 conversation_end。
     * 如果异常处理已发射 conversation_end（conversationClosed=true），则跳过避免重复。</p>
     *
     * <p><b>注意</b>：interruptActive 不在此清理——它需要跨轮持久化以pair interrupt_start（本轮 onToolException）
     * 与 interrupt_end（下轮 afterToolCall ask_user 恢复），见 Rule 7。
     * interruptActive 仅在 afterToolCall 发射 interrupt_end 时清理。
     * lastTodolistFingerprint / prevTodoStatus 在下轮 beforeInvoke 的跨轮快照中重新初始化。</p>
     *
     * @param ctx the ctx value
     */
    @Override
    public void afterInvoke(AgentCallbackContext ctx) {
        String sid = sessionId(ctx);
        EdpaInvocationEventState invocation = EdpaInvocationEventState.get(ctx).orElse(null);
        emitPendingToolFailures(ctx, invocation);
        // A2A 续传：call_versatile 的 ToolInterruptException 导致 invoke 结束，
        // 但 Orchestrator 会 sync 调用远端 agent 并在新 invoke 中续传。
        // 跳过 conversation_end/exit interrupt_start，保持同一用户请求的 conversation 边界。
        if (skipConversationEndForA2aResume(sid, invocation)) {
            return;
        }
        // 出口话术：在 conversation_end 之前发射（EdpaEventRail priority=80 是唯一出口发射者）。
        // 对齐 Python agent.py 第 733-739 行：流末读 response_template → yield InterruptStartEvent。
        String exitContent = emitExitInterruptIfNeeded(ctx, sid);
        emitConversationEnd(ctx, sid, exitContent);
        if (invocation != null) {
            invocation.cleanupClosedCalls(ctx);
        }
        clearAfterInvokeRoundState(sid);
    }

    /**
     * 发射本轮积累的工具失败 ERROR_EVENT，并清空失败表。
     *
     * @param ctx 回调上下文
     * @param invocation 本轮调用状态，可为 null
     */
    private void emitPendingToolFailures(AgentCallbackContext ctx, EdpaInvocationEventState invocation) {
        if (invocation == null) {
            return;
        }
        invocation.failures.forEach((call, type) -> emit(ctx, EdpaEventType.ERROR_EVENT,
                Map.of("stage", "tool", "error_type", type, "content", errorContent(type))));
        invocation.failures.clear();
    }

    /**
     * A2A 续传挂起时跳过 conversation_end，并清理本轮临时字段。
     *
     * @param sid 会话标识
     * @param invocation 本轮调用状态，可为 null
     * @return true 表示应跳过后续 conversation_end 流程
     */
    private boolean skipConversationEndForA2aResume(String sid, EdpaInvocationEventState invocation) {
        if (invocation == null || !invocation.waiting()) {
            return false;
        }
        LOGGER.info("[EDPA-DIAG] afterInvoke sid={} -> A2A resume pending, skip conversation_end", sid);
        stateStore.removeField(sid, FIELD_LAST_TODOLIST_FP);
        stateStore.removeField(sid, FIELD_THINK_OPEN);
        // 调用状态由原子状态管理器保留，恢复轮不重复发射 start。
        stateStore.removeField(sid, FIELD_CONVERSATION_CLOSED);
        stateStore.removeField(sid, FIELD_PREV_TODO_STATUS);
        return true;
    }

    /**
     * 在 conversation_end 前按需发射出口 interrupt_start（response_template）。
     *
     * <p>事件类型用 INTERRUPT_START，interrupt_id="response_template" 与中断路径区分。
     * 当本轮已有 ask_user 中断时不发射（内容冗余）。</p>
     *
     * @param ctx 回调上下文
     * @param sid 会话标识
     * @return 仍需附加到 conversation_end 的出口内容；已单独发射时返回空串
     */
    private String emitExitInterruptIfNeeded(AgentCallbackContext ctx, String sid) {
        String rt = stateStore.getString(sid, FIELD_RESPONSE_TEMPLATE, null);
        if (rt == null || rt.isBlank()) {
            Object rtExtra = ctx.getExtra().get(ScriptConstants.KEY_RESPONSE_TEMPLATE);
            if (rtExtra != null) {
                rt = String.valueOf(rtExtra);
            }
        }
        if (rt == null || rt.isBlank()) {
            return "";
        }
        String exitContent = "";
        if (!stateStore.getBoolean(sid, FIELD_INTERRUPT_ACTIVE, false)) {
            exitContent = rt;
            LOGGER.info("[EDPA-DIAG] afterInvoke sid={} -> emit exit interrupt_start (before conversation_end)", sid);
            emit(ctx, EdpaEventType.INTERRUPT_START,
                    Map.of("content", exitContent, "interrupt_id", "response_template"));
            exitContent = "";
        } else {
            LOGGER.info(
                    "[EDPA-DIAG] afterInvoke sid={} -> skip exit interrupt_start "
                            + "(interrupt active, content redundant)",
                    sid);
        }
        ctx.getExtra().remove(ScriptConstants.KEY_RESPONSE_TEMPLATE);
        stateStore.removeField(sid, FIELD_RESPONSE_TEMPLATE);
        return exitContent;
    }

    /**
     * 清理 afterInvoke 本轮临时状态。
     *
     * <p>interruptActive/interruptIdMap 跨轮持久化，不在此清理；无中断挂起时再清 interrupt 字段。</p>
     *
     * @param sid 会话标识
     */
    private void clearAfterInvokeRoundState(String sid) {
        stateStore.removeField(sid, FIELD_LAST_TODOLIST_FP);
        stateStore.removeField(sid, FIELD_THINK_OPEN);
        stateStore.removeField(sid, FIELD_CONVERSATION_CLOSED);
        stateStore.removeField(sid, FIELD_PREV_TODO_STATUS);
        if (!stateStore.getBoolean(sid, FIELD_INTERRUPT_ACTIVE, false)) {
            stateStore.removeField(sid, FIELD_INTERRUPT_ACTIVE);
            stateStore.removeField(sid, FIELD_INTERRUPT_ID);
        }
    }

    // ═══════════════════════════════════════════════════
    // 私有辅助方法
    // ═══════════════════════════════════════════════════

    /**
     * 发射 conversation_end（带防重入保护）。
     *
     * <p>异常处理（onModelException / onToolException 非中断）可能已发射 conversation_end，
     * afterInvoke 检查 conversationClosed 标记避免重复发射。</p>
     *
     * @param ctx the ctx value
     * @param sid the sid value
     * @param content the content value
     */

    private void emitConversationEnd(AgentCallbackContext ctx, String sid, String content) {
        if (stateStore.getBoolean(sid, FIELD_CONVERSATION_CLOSED, false)) {
            return;
        }
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        if (content != null && !content.isBlank()) {
            payload.put("content", content);
        }
        emit(ctx, EdpaEventType.CONVERSATION_END, payload);
        stateStore.putBoolean(sid, FIELD_CONVERSATION_CLOSED, true);
    }

    /**
     * 无出口话术的 conversation_end 重载（异常/中断路径）。
     *
     * @param ctx the ctx value
     * @param sid the sid value
     */
    private void emitConversationEnd(AgentCallbackContext ctx, String sid) {
        emitConversationEnd(ctx, sid, "");
    }

    // ═══════════════════════════════════════════════════
    // 异常分类（error_type 6 种枚举映射）
    // ═══════════════════════════════════════════════════

    /**
     * 模型异常分类：LLM_TIMEOUT / LLM_AUTH_ERROR / DEPENDENCY_UNAVAILABLE / BAD_GATEWAY /
     * UPSTREAM_INTERNAL / MALFORMED_RESPONSE / NETWORK_ERROR / STREAM_INTERRUPTED / INTERNAL_ERROR。
     *
     * <p>判断优先级：BaseError.StatusCode 枚举 → BaseError 子类型（ExternalServiceError /
     * ExternalDataError）→ cause 原始异常类型 → HTTP 状态码提取 → message 文字匹配 → 兜底。</p>
     *
     * @param ex the ex value
     * @return the result
     */

    private static String classifyModelError(Exception ex) {
        if (ex == null) {
            return "INTERNAL_ERROR";
        }

        // 第一层：框架 BaseError 判断
        if (ex instanceof BaseError be) {
            Optional<String> baseResult = classifyByBaseError(be);
            if (baseResult.isPresent()) {
                return baseResult.get();
            }
        }

        // 第二层：cause 原始异常类型判断
        Throwable cause = ex.getCause();
        if (cause != null) {
            Optional<String> causeResult = classifyByCauseType(cause);
            if (causeResult.isPresent()) {
                return causeResult.get();
            }
        }

        // 第三层：消息文字匹配兜底（含 HTTP 状态码提取）
        String msg = String.valueOf(ex.getMessage()).toLowerCase(Locale.ROOT);
        String cls = ex.getClass().getName().toLowerCase(Locale.ROOT);
        return classifyByMessageFallback(msg, cls);
    }

    /**
     * 基于 BaseError 的 StatusCode 枚举和子类型进行分类。
     *
     * @param be BaseError 异常
     * @return 分类结果，未匹配返回 Optional.empty()
     */
    private static Optional<String> classifyByBaseError(BaseError be) {
        String status = String.valueOf(be.getStatus());
        switch (status) {
            case "MODEL_SERVICE_CONFIG_ERROR" :
                return Optional.of("LLM_AUTH_ERROR");
            case "MODEL_INVOKE_PARAM_ERROR" :
                return Optional.of("INTERNAL_ERROR");
            case "MODEL_CALL_FAILED" :
                break;   // 不立即返回，继续后续子类型 / cause 判断
            default :
                break;   // 不再直接兜底，继续后续判断
        }

        // BaseError 子类型判断（ExternalServiceError / ExternalDataError）
        if (be instanceof ExternalServiceError) {
            return Optional.of(extractHttpErrorType(
                    String.valueOf(be.getMessage()).toLowerCase(Locale.ROOT))
                    .orElse("DEPENDENCY_UNAVAILABLE"));
        }
        if (be instanceof ExternalDataError) {
            return Optional.of("MALFORMED_RESPONSE");
        }

        // MODEL_CALL_FAILED 且非子类型异常 → classifyModelCallFailed 细分
        if ("MODEL_CALL_FAILED".equals(status)) {
            return Optional.of(classifyModelCallFailed(be));
        }
        return Optional.empty();
    }

    /**
     * 基于 cause 原始异常类型进行分类。
     *
     * @param cause 原始 cause 异常
     * @return 分类结果，未匹配返回 Optional.empty()
     */
    private static Optional<String> classifyByCauseType(Throwable cause) {
        // 超时判断（对齐 classifyModelCallFailed）
        if (cause instanceof java.net.http.HttpTimeoutException
                || cause instanceof java.net.SocketTimeoutException) {
            return Optional.of("LLM_TIMEOUT");
        }
        // Jackson 解析异常 → MALFORMED_RESPONSE
        if (cause instanceof JsonProcessingException
                || cause instanceof JsonMappingException) {
            return Optional.of("MALFORMED_RESPONSE");
        }
        // 网络断流 → NETWORK_ERROR
        if (cause instanceof java.net.SocketException
                || cause instanceof java.net.ConnectException
                || cause instanceof java.net.UnknownHostException) {
            return Optional.of("NETWORK_ERROR");
        }
        // 流式中断 → STREAM_INTERRUPTED
        if (cause instanceof java.net.ProtocolException
                || cause instanceof java.io.EOFException) {
            return Optional.of("STREAM_INTERRUPTED");
        }
        return Optional.empty();
    }

    /**
     * 基于异常消息和类名进行兜底分类（含 HTTP 状态码提取）。
     *
     * @param msg 异常消息（已转小写）
     * @param cls 异常类名（已转小写）
     * @return error_type 字符串（必有值）
     */
    private static String classifyByMessageFallback(String msg, String cls) {
        // HTTP 状态码提取
        Optional<String> httpErrorType = extractHttpErrorType(msg);
        if (httpErrorType.isPresent()) {
            return httpErrorType.get();
        }

        // 兜底：退化为文字匹配
        if (msg.contains("timeout") || msg.contains("timed out") || cls.contains("timeout")) {
            return "LLM_TIMEOUT";
        }
        if (msg.contains("401") || msg.contains("unauthorized") || msg.contains("auth")) {
            return "LLM_AUTH_ERROR";
        }
        // Jackson 类名兜底
        if (cls.contains("json") || cls.contains("jackson")) {
            return "MALFORMED_RESPONSE";
        }
        // 网络/流式类名兜底
        if (cls.contains("socket") || cls.contains("connect")) {
            return "NETWORK_ERROR";
        }
        if (cls.contains("protocol") || cls.contains("eof")) {
            return "STREAM_INTERRUPTED";
        }

        return "INTERNAL_ERROR";
    }

    /**
     * 判断已分类的错误类型是否为可重试的瞬态故障。
     *
     * @param errorType 已分类的错误类型（classifyModelError 的返回值）
     * @return true 表示可重试
     */
    private static boolean isRetryableErrorType(String errorType) {
        if (errorType == null) {
            return false;
        }
        return switch (errorType) {
            case "NETWORK_ERROR", "STREAM_INTERRUPTED", "LLM_TIMEOUT",
                "DEPENDENCY_UNAVAILABLE", "BAD_GATEWAY", "UPSTREAM_INTERNAL",
                "MALFORMED_RESPONSE" -> true;
            case "LLM_AUTH_ERROR", "INTERNAL_ERROR", "TOOL_TIMEOUT",
                "INVALID_TOOL_OUTPUT", "DEPENDENCY_VIOLATION" -> false;
            default -> false;
        };
    }

    private static String classifyModelCallFailed(BaseError be) {
        Throwable cause = be.getCause();
        if (cause != null) {
            if (cause instanceof java.net.http.HttpTimeoutException) {
                return "LLM_TIMEOUT";
            }
            // Jackson 解析异常 → MALFORMED_RESPONSE
            if (cause instanceof JsonProcessingException
                    || cause instanceof JsonMappingException) {
                return "MALFORMED_RESPONSE";
            }
            // 网络断流 → NETWORK_ERROR
            if (cause instanceof java.net.SocketException
                    || cause instanceof java.net.ConnectException
                    || cause instanceof java.net.UnknownHostException) {
                return "NETWORK_ERROR";
            }
            // 流式中断 → STREAM_INTERRUPTED
            if (cause instanceof java.net.ProtocolException
                    || cause instanceof java.io.EOFException) {
                return "STREAM_INTERRUPTED";
            }
            String cm = String.valueOf(cause.getMessage()).toLowerCase(Locale.ROOT);
            if (cm.contains("401") || cm.contains("unauthorized")) {
                return "LLM_AUTH_ERROR";
            }
            // HTTP 状态码提取
            Optional<String> httpType = extractHttpErrorType(cm);
            if (httpType.isPresent()) {
                return httpType.get();
            }
        }
        String msg = String.valueOf(be.getMessage()).toLowerCase(Locale.ROOT);
        if (msg.contains("timeout") || msg.contains("timed out")) {
            return "LLM_TIMEOUT";
        }
        if (msg.contains("401") || msg.contains("unauthorized") || msg.contains("auth")) {
            return "LLM_AUTH_ERROR";
        }
        // HTTP 状态码提取
        Optional<String> httpType = extractHttpErrorType(msg);
        if (httpType.isPresent()) {
            return httpType.get();
        }
        return "INTERNAL_ERROR";
    }

    /**
     * 从异常消息中提取 HTTP 状态码并映射为 error_type。
     * 匹配模式："HTTP 503: ..." / "HTTP 502: ..." / "HTTP 500: ..."
     *
     * @param msg 异常消息（已转小写）
     * @return 映射的 error_type，若未匹配返回 Optional.empty()
     */
    private static Optional<String> extractHttpErrorType(String msg) {
        if (msg == null) {
            return Optional.empty();
        }
        // 正则匹配 "http 5xx" 模式（使用预编译 Pattern）
        Matcher m = HTTP_STATUS_PATTERN.matcher(msg);
        if (m.find()) {
            int code = Integer.parseInt(m.group(1));
            switch (code) {
                case 503: return Optional.of("DEPENDENCY_UNAVAILABLE");
                case 502: return Optional.of("BAD_GATEWAY");
                case 500: return Optional.of("UPSTREAM_INTERNAL");
                case 504: return Optional.of("LLM_TIMEOUT");           // 网关超时等同于上游超时
                case 429: return Optional.of("DEPENDENCY_UNAVAILABLE"); // 限流 → 服务暂不可用
                default:
                    if (code >= 500 && code < 600) {
                        return Optional.of("DEPENDENCY_UNAVAILABLE");   // 其他 5xx 统一归为下游不可用
                    }
                    break;
            }
        }
        return Optional.empty();
    }

    /**
     * 工具异常分类：TOOL_TIMEOUT / INVALID_TOOL_OUTPUT / DEPENDENCY_VIOLATION /
     * DEPENDENCY_UNAVAILABLE / BAD_GATEWAY / UPSTREAM_INTERNAL / NETWORK_ERROR /
     * STREAM_INTERRUPTED / INTERNAL_ERROR。
     *
     * @param ex the ex value
     * @return the result
     */

    private static String classifyToolError(Exception ex) {
        if (ex == null) {
            return "INTERNAL_ERROR";
        }
        // cause 异常类型判断
        Throwable cause = ex.getCause();
        if (cause != null) {
            if (cause instanceof java.net.SocketException
                    || cause instanceof java.net.ConnectException
                    || cause instanceof java.net.UnknownHostException) {
                return "NETWORK_ERROR";
            }
            if (cause instanceof java.net.ProtocolException
                    || cause instanceof java.io.EOFException) {
                return "STREAM_INTERRUPTED";
            }
        }

        String msg = String.valueOf(ex.getMessage()).toLowerCase(Locale.ROOT);
        String cls = ex.getClass().getName().toLowerCase(Locale.ROOT);

        // HTTP 状态码提取
        Optional<String> httpType = extractHttpErrorType(msg);
        if (httpType.isPresent()) {
            return httpType.get();
        }

        if (msg.contains("timeout") || msg.contains("timed out") || cls.contains("timeout")) {
            return "TOOL_TIMEOUT";
        }
        if (msg.contains("json") || msg.contains("parse") || msg.contains("invalid") || cls.contains("jsonparse")
                || cls.contains("jsonmapping")) {
            return "INVALID_TOOL_OUTPUT";
        }
        if (msg.contains("依赖") || msg.contains("depend") || msg.contains("循环")) {
            return "DEPENDENCY_VIOLATION";
        }
        // 网络/流式类名兜底
        if (cls.contains("socket") || cls.contains("connect")) {
            return "NETWORK_ERROR";
        }
        if (cls.contains("protocol") || cls.contains("eof")) {
            return "STREAM_INTERRUPTED";
        }
        return "INTERNAL_ERROR";
    }

    /**
     * error_type → 用户可见话术映射。
     *
     * @param errorType the errorType value
     * @return the result
     */

    private static String errorContent(String errorType) {
        switch (errorType) {
            case "LLM_TIMEOUT" :
                return "LLM 调用超时，请稍后重试";
            case "LLM_AUTH_ERROR" :
                return "LLM 认证失败，请检查 API Key 配置";
            case "INVALID_TOOL_OUTPUT" :
                return "工具返回数据格式错误";
            case "TOOL_TIMEOUT" :
                return "工具执行超时，请稍后重试";
            case "DEPENDENCY_VIOLATION" :
                return "任务依赖校验失败，存在缺失或循环依赖";
            case "DEPENDENCY_UNAVAILABLE" :
                return "服务暂不可用，请稍后重试";
            case "BAD_GATEWAY" :
                return "上游网关异常，请稍后重试";
            case "UPSTREAM_INTERNAL" :
                return "上游服务内部错误，请稍后重试";
            case "MALFORMED_RESPONSE" :
                return "服务返回数据异常，请稍后重试";
            case "NETWORK_ERROR" :
                return "网络连接异常，请检查网络后重试";
            case "STREAM_INTERRUPTED" :
                return "数据传输中断，请稍后重试";
            default :
                return "系统内部错误，请稍后重试";
        }
    }

    /**
     * 静默初始化 todo 状态追踪（beforeInvoke 时调用，不发事件）。
     *
     * <p>设计文档 v1.1 Rule 9：conversation_start 不再发跨轮 todolist。
     * 本方法只加载当前 todos 并初始化 lastTodolistFingerprint 与 prevTodoStatus，
     * 供后续 afterToolCall 检测状态转移，<b>不发 todolist_start/item/end</b>。</p>
     *
     * @param ctx the ctx value
     * @param sid the sid value
     */

    private void initTodoStateSilent(AgentCallbackContext ctx, String sid) {
        List<TodoItem> todos = loadCurrentTodos(ctx);
        if (todos == null || todos.isEmpty()) {
            return;
        }
        stateStore.putString(sid, FIELD_LAST_TODOLIST_FP, fingerprint(todos));
        updatePrevTodoStatus(sid, todos);
    }

    /**
     * 发射 todo 事件（afterToolCall 中 todo_create/todo_modify 后调用）。
     *
     * <p>设计文档 v1.1 §7.3 + Rule 4/5/10/11：每次状态变化必发 todolist（逐条），
     * 位置由"不进 [todo_start…todo_end] 对内部"决定：</p>
     * <ul>
     *     <li>todo_end 转移（IN_PROGRESS→COMPLETED/CANCELLED）：先 todo_end，后 todolist（Rule 10）。</li>
     *     <li>todo_start 转移（建表/PENDING→IN_PROGRESS）：先 todolist，后 todo_start（Rule 11）。</li>
     *     <li>路径切换（PENDING→CANCELLED）：独立 todolist（无 todo_start/todo_end，Rule 4④）。</li>
     * </ul>
     *
     * @param ctx the ctx value
     */

    private void emitTodoEvents(AgentCallbackContext ctx) {
        List<TodoItem> todos = loadCurrentTodos(ctx);
        if (todos == null || todos.isEmpty()) {
            // ★ UC-26: 空列表仍发射 todolist_start → todolist_end pair（无 item），保证事件pair完整
            emitEmptyTodolistPair(ctx);
            return;
        }

        String sid = sessionId(ctx);
        String fp = fingerprint(todos);
        String lastFp = stateStore.getString(sid, FIELD_LAST_TODOLIST_FP, null);
        boolean changed = !fp.equals(lastFp);
        LOGGER.info("[EDPA-DIAG] emitTodoEvents todos={}, fpChanged={} (prev={} new={})", todos.size(), changed, lastFp,
                fp);

        Map<String, TodoStatus> prevMap = stateStore.getJson(sid, FIELD_PREV_TODO_STATUS,
                new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, TodoStatus>>() {})
                .orElseGet(LinkedHashMap::new);
        boolean[] flags = detectTodoTransfers(todos, prevMap);

        // ① end 转移：发 todo_end
        if (flags[0]) {
            emitTodoEnds(ctx, todos, prevMap);
        }

        // ①.5 延迟 think：在 todo_end 之后、todolist 之前发射（使 tool_end → todo_end → think → todolist）
        Object pendingThink = ctx.getExtra().get(KEY_PENDING_THINK);
        if (pendingThink != null) {
            String thinkContent = String.valueOf(pendingThink);
            emitThinkPair(ctx, sid, thinkContent);
            ctx.getExtra().remove(KEY_PENDING_THINK);
            LOGGER.info("[EDPA-DIAG] emitTodoEvents sid={} -> emit delayed think after todo_end", sid);
        }

        // ★ 注意：planning_start 已在 afterModelCall 中提前发射（调整后顺序为 planning_start → think → todolist）
        // emitTodoEvents 中不再处理 planning_start，避免重复发射

        // ② todolist 刷新：只发1次（end + start 合并，消除重复）
        if (changed) {
            emitTodolistPerItem(ctx, todos);
        }

        // ③ start 转移：发 todo_start
        if (flags[1]) {
            emitTodoStarts(ctx, todos, prevMap);
        }

        if (changed) {
            stateStore.putString(sid, FIELD_LAST_TODOLIST_FP, fp);
        }
        updatePrevTodoStatus(sid, todos);

        setTodoRedisTtl(sid);
    }

    private void setTodoRedisTtl(String sessionId) {
        // 续期 key 必须经与写入侧 KvTodoStorage#buildKey 相同的租户解析（draft-todo-ttl-key-mismatch
        // 整改）：多实例下写入键带实例前缀，裸键 EXPIRE 恒 miss；无租户绑定时解析为原键，
        // 单实例逐字节不变。经统一接口续期（故障直接抛出，不再吞掉）。
        String key = TenantKVStoreKeyResolver.resolveKey(sessionId + ":todo");
        long expired = EdpaRedisAccess.requireRedisClient().expire(key, TODO_REDIS_TTL_SECONDS);
        if (expired > 0) {
            LOGGER.info("[EDPA-DIAG] setTodoRedisTtl sid={} key={} ttl={}s",
                    sessionId, key, TODO_REDIS_TTL_SECONDS);
        } else {
            LOGGER.warn("[EDPA-DIAG] setTodoRedisTtl sid={} key={} not found", sessionId, key);
        }
    }

    private void emitEmptyTodolistPair(AgentCallbackContext ctx) {
        LOGGER.info("[EDPA-DIAG] emitTodoEvents todos empty, emit empty todolist pair (UC-26)");
        emit(ctx, EdpaEventType.TODOLIST_START,
                Map.of("content", scripts != null ? ScriptResolver.todolistStart(scripts) : ""));
        emit(ctx, EdpaEventType.TODOLIST_END,
                Map.of("content", scripts != null ? ScriptResolver.todolistEnd(scripts) : ""));
    }

    private static boolean[] detectTodoTransfers(List<TodoItem> todos, Map<String, TodoStatus> prevMap) {
        boolean hasEnd = false;
        boolean hasStart = false;
        boolean hasPathSwitch = false;
        for (TodoItem todo : todos) {
            TodoStatus cur = todo.getStatus();
            TodoStatus prev = prevMap.get(todo.getId());
            if (isInProgress(cur) && !isInProgress(prev)) {
                hasStart = true;
            }
            if (isCompletedLike(cur) && isInProgress(prev)) {
                hasEnd = true;
            }
            if (cur == TodoStatus.CANCELLED && isInProgress(prev)) {
                hasEnd = true;
            }
            if (cur == TodoStatus.CANCELLED && !isInProgress(prev) && prev != TodoStatus.CANCELLED && prev != null) {
                hasPathSwitch = true;
            }
        }
        return new boolean[] {hasEnd, hasStart, hasPathSwitch};
    }

    /**
     * 发射 todolist_start -> todolist_item{单条}×N -> todolist_end（逐条，Rule 12）。
     *
     * <p>设计文档 v1.1 Rule 12：N 条 todo = N 个 todolist_item 事件，每个携带单条 todo（非 tasks 数组）。</p>
     *
     * @param ctx the ctx value
     * @param todos the todos value
     */

    private void emitTodolistPerItem(AgentCallbackContext ctx, List<TodoItem> todos) {
        emit(ctx, EdpaEventType.TODOLIST_START, Map.of("content", ScriptResolver.todolistStart(scripts)));
        for (TodoItem todo : todos) {
            emit(ctx, EdpaEventType.TODOLIST_ITEM, toTaskMap(todo));
        }
        emit(ctx, EdpaEventType.TODOLIST_END, Map.of("content", ScriptResolver.todolistEnd(scripts)));
    }

    /**
     * 发射 todo_start{PENDING/null → IN_PROGRESS}（任务开始执行）。
     *
     * <p>设计文档 v1.1 Rule 5：PENDING/null→IN_PROGRESS 发 todo_start。</p>
     *
     * @param ctx the ctx value
     * @param todos the todos value
     * @param prevMap the prevMap value
     */

    private void emitTodoStarts(AgentCallbackContext ctx, List<TodoItem> todos, Map<String, TodoStatus> prevMap) {
        Object intentObj = ctx.getExtra().getOrDefault(KEY_LAST_QUERY_INTENT, "");
        String queryIntent = intentObj instanceof String s ? s : "";
        for (TodoItem todo : todos) {
            TodoStatus current = todo.getStatus();
            TodoStatus prev = prevMap.get(todo.getId());
            if (isInProgress(current) && !isInProgress(prev)) {
                LOGGER.info("[EDPA-DIAG] emitTodoStarts todo {} {}->IN_PROGRESS -> emit todo_start", todo.getId(),
                        prev);
                emit(ctx, EdpaEventType.TODO_START, Map.of("id", todo.getId(), "content",
                        ScriptResolver.todoStart(scripts, queryIntent, safe(todo.getContent()))));
            }
        }
    }

    /**
     * 发射 todo_end{IN_PROGRESS → COMPLETED/CANCELLED}（与 todo_start pair）。
     *
     * <p>设计文档 v1.1 Rule 5：IN_PROGRESS→COMPLETED/DONE 发 todo_end{completed}；
     * IN_PROGRESS→CANCELLED 发 todo_end{cancelled}。PENDING→CANCELLED（路径切换）在此不发，
     * 由 emitTodoEvents 的路径切换分支发独立 todolist（Rule 4④）。</p>
     *
     * @param ctx the ctx value
     * @param todos the todos value
     * @param prevMap the prevMap value
     */

    private void emitTodoEnds(AgentCallbackContext ctx, List<TodoItem> todos, Map<String, TodoStatus> prevMap) {
        Object intentObj = ctx.getExtra().getOrDefault(KEY_LAST_QUERY_INTENT, "");
        String queryIntent = intentObj instanceof String s ? s : "";
        for (TodoItem todo : todos) {
            TodoStatus current = todo.getStatus();
            TodoStatus prev = prevMap.get(todo.getId());

            // IN_PROGRESS → COMPLETED/DONE：todo_end{completed}
            if (isCompletedLike(current) && isInProgress(prev)) {
                LOGGER.info("[EDPA-DIAG] emitTodoEnds todo {} IN_PROGRESS->COMPLETED -> emit todo_end(completed)",
                        todo.getId());
                emit(ctx, EdpaEventType.TODO_END, Map.of("id", todo.getId(), "content",
                        ScriptResolver.todoEnd(scripts, queryIntent, safe(todo.getContent())), "status", "completed"));
            }

            // IN_PROGRESS → CANCELLED：todo_end{cancelled}
            if (current == TodoStatus.CANCELLED && isInProgress(prev)) {
                LOGGER.info("[EDPA-DIAG] emitTodoEnds todo {} IN_PROGRESS->CANCELLED -> emit todo_end(cancelled)",
                        todo.getId());
                emit(ctx, EdpaEventType.TODO_END, Map.of("id", todo.getId(), "content",
                        ScriptResolver.todoEnd(scripts, queryIntent, safe(todo.getContent())), "status", "cancelled"));
            }
        }
    }

    /**
     * 更新 prevTodoStatus 快照（供下次状态转移比较）。
     *
     * @param sid the sid value
     * @param todos the todos value
     */

    private void updatePrevTodoStatus(String sid, List<TodoItem> todos) {
        Map<String, TodoStatus> map = new LinkedHashMap<>();
        for (TodoItem todo : todos) {
            map.put(todo.getId(), todo.getStatus());
        }
        stateStore.putJson(sid, FIELD_PREV_TODO_STATUS, map);
    }

    /**
     * 读取当前会话的 todos。
     *
     * <p>主路径：通过 agent-core 的 TodoStorage 读取（KvTodoStorage 走统一 Redis KV 存储），
     * 与 Core TaskPlanningRail 共享同一存储，无需 dual-path sync。</p>
     *
     * <p>TodoStorage 不可用（如单元测试 mock DeepAgent 无 workspace）或加载失败时返回空列表
     * （FEAT-053 移除 TaskPlanningCache 惰性回退，保证事件发射逻辑可被确定性单测驱动）。</p>
     *
     * @param ctx the ctx value
     * @return the result
     */

    private List<TodoItem> loadCurrentTodos(AgentCallbackContext ctx) {
        String rawSid = sessionId(ctx);

        // ★ agent-core TodoStorage：与 Core TaskPlanningRail 共享同一 KV 存储
        Optional<TodoStorage> storageOpt = getTodoStorage();
        if (storageOpt.isEmpty()) {
            LOGGER.debug("[EDPA-DIAG] LOAD_CURRENT_TODOS source=NONE session={} items=0", rawSid);
            return new ArrayList<>();
        }
        String sid = TodoSessionResolver.sanitizeSessionId(rawSid);
        try {
            List<TodoItem> todos = storageOpt.get().load(sid);
            int size = todos == null ? 0 : todos.size();
            LOGGER.debug("[EDPA-DIAG] LOAD_CURRENT_TODOS source=STORAGE session={} items={}", rawSid, size);
            return todos != null ? todos : new ArrayList<>();
        } catch (IOException | IllegalStateException e) {
            LOGGER.warn("[EDPA-DIAG] LOAD_CURRENT_TODOS storage load failed, fallback to empty list: {}",
                    e.getMessage());
            return new ArrayList<>();
        }
    }

    /**
     * lazy 创建 TodoStorage，通过 deepAgent.getKvStore() 获取共享 KV 存储。
     * FEAT-053：统一接入后 kvStore 确定性供给，删除 FileTodoStorage 文件回退。
     *
     * @return TodoStorage 实例的 Optional，kvStore 不可用时返回 Optional.empty()
     */
    private Optional<TodoStorage> getTodoStorage() {
        if (todoStorage != null) {
            return Optional.of(todoStorage);
        }
        try {
            BaseKVStore kvStore = deepAgent.getKvStore();
            if (kvStore == null) {
                LOGGER.warn("[EDPA-DIAG] getTodoStorage: kvStore null, skip todo storage init");
                return Optional.empty();
            }
            todoStorage = new KvTodoStorage(kvStore);
            return Optional.of(todoStorage);
        } catch (IllegalStateException | NullPointerException e) {
            LOGGER.warn("[EDPA-DIAG] getTodoStorage: kvStore unavailable: {}", e.getMessage());
        }
        return Optional.empty();
    }

    // ═══════════════════════════════════════════════════
    // 静态辅助方法
    // ═══════════════════════════════════════════════════

    private static boolean isBusinessTool(String toolName) {
        return TOOL_CALL_MCP.equals(toolName) || isA2aDelegateTool(toolName);
    }

    /**
     * 判断是否为 A2A 委托类工具（call_versatile 或 call_subagent）。
     *
     * @param toolName 工具名称
     * @return true 如果是 A2A 委托类工具
     */
    private static boolean isA2aDelegateTool(String toolName) {
        return TOOL_CALL_VERSATILE.equals(toolName) || TOOL_CALL_SUBAGENT.equals(toolName);
    }

    /**
     * 把工具原始入参归一为 Map<String,Object>（Map 直转 / JSON 字符串解析）。
     *
     * @param rawArgs the rawArgs value
     * @return the result
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> normalizeToolArgs(Object rawArgs) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (rawArgs instanceof Map<?, ?> map) {
            map.forEach((k, v) -> result.put(String.valueOf(k), v));
            return result;
        }
        if (rawArgs instanceof String s && !s.isBlank()) {
            try {
                com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
                Map<String, Object> parsed = mapper.readValue(s,
                        new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {
                        });
                return parsed != null ? parsed : result;
            } catch (JsonProcessingException e) {
                LOGGER.warn("[EDPA-DIAG] normalizeToolArgs: failed to parse toolArgs JSON, err={}", e.getMessage());
            }
        }
        return result;
    }

    /**
     * 检测 LLM 本轮是否只调用 todo_modify（无业务工具、无 todo_create、无 ask_user）。
     *
     * <p>用于延迟 think 发射：当 LLM 本轮只调 todo_modify 时，think 是"状态更新推理"，
     * 应放在 todo_end 之后、todolist 之前，使事件流为 tool_end → todo_end → think → todolist。</p>
     *
     * @param msg the msg value
     * @return the result
     */

    private static boolean isOnlyTodoModify(AssistantMessage msg) {
        List<ToolCall> tcs = msg.getToolCalls();
        if (tcs == null || tcs.isEmpty()) {
            return false;
        }
        for (ToolCall tc : tcs) {
            if (tc == null) {
                continue;
            }
            String name = tc.getName();
            if (!ToolConstants.TODO_MODIFY.equals(name)) {
                return false; // 有非 todo_modify 的工具调用
            }
        }
        return true;
    }

    // ═══════════════════════════════════════════════════
    // 固定帧 think_chunk 切分（对齐 Python select_fixed_scripts）
    // ═══════════════════════════════════════════════════

    /**
     * 阶段检测：planning（第1轮）/ executing（工具后）/ resuming（中断恢复后）。
     *
     * @param ctx the ctx value
     * @return the result
     */

    private String detectPhase(AgentCallbackContext ctx) {
        if (Boolean.TRUE.equals(ctx.getExtra().get(KEY_JUST_RESUMED))) {
            return "resuming";
        }
        Object countObj = ctx.getExtra().getOrDefault(KEY_THINK_TURN_COUNT, 0);
        int turnCount = countObj instanceof Number n ? n.intValue() : 0;
        return turnCount == 0 ? "planning" : "executing";
    }

    /**
     * 从 ask_user 工具入参中提取 LLM 生成的 question 文本（UC-C02: interrupt_source=llm 时使用）。
     *
     * @param ctx the ctx value
     * @return the result
     */

    @SuppressWarnings("unchecked")
    private String extractAskUserQuestion(AgentCallbackContext ctx) {
        if (ctx.getInputs() instanceof ToolCallInputs inputs) {
            Object args = inputs.getToolArgs();
            if (args instanceof Map<?, ?> map) {
                Object q = map.get("question");
                if (q != null && !String.valueOf(q).isBlank()) {
                    return String.valueOf(q);
                }
            } else if (args instanceof String s && !s.isBlank()) {
                try {
                    Map<String, Object> parsed = new com.fasterxml.jackson.databind.ObjectMapper().readValue(s,
                            new com.fasterxml.jackson.core.type.TypeReference
                                    <java.util.LinkedHashMap<String, Object>>() {
                            });
                    Object q = parsed.get("question");
                    if (q != null && !String.valueOf(q).isBlank()) {
                        return String.valueOf(q);
                    }
                } catch (JsonProcessingException ignore) {
                    // 非 JSON
                }
            } else {
                LOGGER.warn("unexpected args type: {}", args == null ? "null" : args.getClass());
            }
        }
        return "";
    }

    /**
     * 获取用户原始 query 文本。
     *
     * @param ctx the ctx value
     * @return the result
     */

    private String getUserQuery(AgentCallbackContext ctx) {
        // 优先从 extra 缓存读取
        Object userInput = ctx.getExtra().getOrDefault("_edp_user_input", "");
        if (userInput instanceof String s && !s.isBlank()) {
            return s;
        }

        // 兜底：从 ModelContext 获取最后一条 UserMessage
        try {
            var modelContext = ctx.getContext();
            if (modelContext != null) {
                var messages = modelContext.getMessages();
                String text = findLastUserMessageText(messages).orElse(null);
                if (text != null) {
                    ctx.getExtra().put("_edp_user_input", text);
                    return text;
                }
            }
        } catch (IllegalStateException | NullPointerException e) {
            LOGGER.debug("[EDPA-DIAG] getUserQuery fallback failed: {}", e.getMessage());
        }
        return "";
    }

    private static Optional<String> findLastUserMessageText(List<?> messages) {
        if (messages == null || messages.isEmpty()) {
            return Optional.empty();
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            var msg = messages.get(i);
            if (msg == null) {
                continue;
            }
            if (msg instanceof UserMessage um) {
                String text = um.getContentAsString();
                if (text != null && !text.isBlank()) {
                    return Optional.of(text);
                }
            }
        }
        return Optional.empty();
    }

    /**
     * 发射 think 对（固定帧模式或真实 token 模式）。
     *
     * @param ctx the ctx value
     * @param sid the sid value
     * @param realThinkContent the realThinkContent value
     */

    private void emitThinkPair(AgentCallbackContext ctx, String sid, String realThinkContent) {
        stateStore.putBoolean(sid, FIELD_THINK_OPEN, true);
        emit(ctx, EdpaEventType.THINK_START, Map.of());

        if (ScriptResolver.isFixedScriptMode(scripts)) {
            String phase = detectPhase(ctx);
            String userQuery = getUserQuery(ctx);
            List<String> scriptsList = ScriptResolver.selectFixedScripts(scripts, phase, userQuery);
            if (!scriptsList.isEmpty()) {
                int charsPerFrame = ScriptResolver.parseIntOrDefault(scripts.getTemplate(FK_PREFIX + "chars_per_frame")
                        .orElse(null), 4);
                int minIntervalMs = ScriptResolver.parseIntOrDefault(scripts.getTemplate(FK_PREFIX + "min_interval_ms")
                        .orElse(null), 0);
                int tokensBetweenFrames = ScriptResolver
                        .parseIntOrDefault(scripts.getTemplate(FK_PREFIX + "tokens_between_frames").orElse(null), 0);
                List<String> frames = ScriptResolver.splitFixedScriptsIntoFrames(scriptsList, charsPerFrame);

                // UC-B03: 帧间节奏控制（对齐 Python FixedScriptFeeder.feed_token）
                // 不丢帧：所有帧全部推送（保证话术完整性）
                // 有节奏：tokens_between_frames 转换为 sleep 时长（1 token ≈ 25ms 估算）
                //        配合 min_interval_ms 取较大值，既保证最小间隔，又自适应 LLM 思考节奏
                long frameIntervalMs = minIntervalMs;
                if (tokensBetweenFrames > 0) {
                    // tokens_between_frames 作为 sleep 系数：值越大节奏越舒缓
                    // 与 min_interval_ms 取较大值，保证基础间隔
                    frameIntervalMs = Math.max(minIntervalMs, tokensBetweenFrames * 25L);
                }
                emitFixedFrameChunks(ctx, frames, frameIntervalMs);
            }
            LOGGER.info("[EDPA-DIAG] sid={} phase={} -> fixed_frame think (frames={})", sid, phase, scriptsList.size());
        } else {
            if (!realThinkContent.isBlank()) {
                emit(ctx, EdpaEventType.THINK_CHUNK, Map.of("content", realThinkContent));
            }
        }

        emit(ctx, EdpaEventType.THINK_END, Map.of());
        stateStore.putBoolean(sid, FIELD_THINK_OPEN, false);

        Object countObj2 = ctx.getExtra().getOrDefault(KEY_THINK_TURN_COUNT, 0);
        int turnCount = countObj2 instanceof Number n ? n.intValue() : 0;
        ctx.getExtra().put(KEY_THINK_TURN_COUNT, turnCount + 1);
        ctx.getExtra().remove(KEY_JUST_RESUMED);
    }

    private void emitFixedFrameChunks(AgentCallbackContext ctx, List<String> frames, long frameIntervalMs) {
        int totalFrames = frames.size();
        for (int i = 0; i < totalFrames; i++) {
            emit(ctx, EdpaEventType.THINK_CHUNK, Map.of("content", frames.get(i)));

            // 最后一帧不 sleep（think_end 紧接其后）
            if (i < totalFrames - 1 && frameIntervalMs > 0) {
                try {
                    Thread.sleep(frameIntervalMs);
                } catch (InterruptedException ignored) {
                    // Sleep interrupted; continue emitting remaining frames without delay
                }
            }
        }
    }

    private static boolean isInProgress(TodoStatus status) {
        return status == TodoStatus.IN_PROGRESS;
    }

    private static boolean isCompletedLike(TodoStatus status) {
        return status == TodoStatus.COMPLETED || status == TodoStatus.DONE;
    }

    /**
     * 判断当前 model call 是否是最终回答。
     *
     * <p>条件：finish_reason=stop 且 AssistantMessage 不含 tool_calls（§7.2）。</p>
     *
     * @param msg the msg value
     * @return the result
     */

    private static boolean isFinalAnswer(AssistantMessage msg) {
        String finishReason = msg.getFinishReason();
        boolean hasToolCalls = msg.getToolCalls() != null && !msg.getToolCalls().isEmpty();
        return "stop".equals(finishReason) && !hasToolCalls;
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    private static String sessionId(AgentCallbackContext ctx) {
        try {
            return ctx.getSession().getSessionId();
        } catch (IllegalStateException | NullPointerException e) {
            // Tracing is a presentation concern, including failures from host session implementations.
            return "unknown";
        }
    }

    /**
     * 单条 todo → Map（供 todolist_item 逐条 payload，Rule 12）。
     *
     * @param todo the todo value
     * @return the result
     */

    private static Map<String, Object> toTaskMap(TodoItem todo) {
        Map<String, Object> task = new LinkedHashMap<>();
        task.put("id", todo.getId());
        task.put("content", todo.getContent());
        task.put("description", todo.getDescription());
        task.put("status", todo.getStatus() != null ? todo.getStatus().name().toLowerCase(Locale.ROOT) : null);
        task.put("depends_on", todo.getDependsOn());
        return task;
    }

    private static String fingerprint(List<TodoItem> todos) {
        StringBuilder sb = new StringBuilder();
        for (TodoItem todo : todos) {
            sb.append(todo.getId()).append(':').append(todo.getStatus()).append('|').append(todo.getDependsOn())
                    .append(';');
        }
        return sb.toString();
    }

    // ── 诊断日志（[EDPA-DIAG] 前缀，定位事件流与预期不一致的偏离点）──

    /**
     * 记录 LLM 模型响应的关键信息：finish_reason / tool_calls 数量与名称 / 文本预览 / 当前 todo 缓存。
     *
     * @param ctx the ctx value
     * @param inputs the inputs value
     */

    private void diagModelResponse(AgentCallbackContext ctx, ModelCallInputs inputs) {
        try {
            Object response = inputs.getResponse();
            String finishReason = "n/a";
            int toolCallCount = 0;
            String toolNames = "";
            String contentPreview = "";
            String reasoningPreview = "";
            if (response instanceof AssistantMessage msg) {
                finishReason = msg.getFinishReason();
                List<ToolCall> tcs = msg.getToolCalls();
                toolCallCount = tcs == null ? 0 : tcs.size();
                toolNames = collectToolNames(tcs);
                contentPreview = safe(msg.getContentAsString());
                reasoningPreview = safe(msg.getReasoningContent());
            }
            LOGGER.info(
                    "[EDPA-DIAG] MODEL_RESPONSE finishReason={}, toolCalls={}, toolNames=[{}], "
                            + "reasoningPreview=[{}], contentPreview=[{}], todos={}",
                    finishReason, toolCallCount, toolNames, truncate(reasoningPreview, 200),
                    truncate(contentPreview, 300), diagTodosSummary(ctx));
        } catch (IllegalStateException e) {
            LOGGER.warn("[EDPA-DIAG] model response diag failed: {}", e.getMessage());
        }
    }

    private static String collectToolNames(List<ToolCall> tcs) {
        if (tcs == null || tcs.isEmpty()) {
            return "";
        }
        StringBuilder names = new StringBuilder();
        for (ToolCall tc : tcs) {
            if (names.length() > 0) {
                names.append(",");
            }
            names.append(tc.getName());
        }
        return names.toString();
    }

    /**
     * 汇总当前会话 todo 缓存：数量 + 每项 content=status。
     *
     * @param ctx the ctx value
     * @return the result
     */

    private String diagTodosSummary(AgentCallbackContext ctx) {
        try {
            List<TodoItem> todos = loadCurrentTodos(ctx);
            if (todos == null || todos.isEmpty()) {
                return "[]";
            }
            StringBuilder sb = new StringBuilder();
            sb.append("count=").append(todos.size()).append(", [");
            for (int i = 0; i < todos.size(); i++) {
                TodoItem t = todos.get(i);
                if (i > 0) {
                    sb.append("; ");
                }
                sb.append(safe(t.getContent())).append('=').append(t.getStatus() != null ? t.getStatus().name() : "?");
            }
            sb.append("]");
            return sb.toString();
        } catch (IllegalStateException e) {
            return "diagErr:" + e.getMessage();
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        String one = s.replaceAll("\\s+", " ").trim();
        return one.length() <= max ? one : one.substring(0, max) + "...";
    }

    /**
     * 核心方法：发射事件到输出流。
     *
     * <p>统一事件格式：event + timestamp + conversation_id + payload。
     * 通过 {@code Session.writeStream(OutputSchema(type="custom", payload=eventMap))} 输出。</p>
     *
     * @param ctx       回调上下文
     * @param eventType 事件类型
     * @param payload   事件负载
     *
     * @param type the type value
     */

    private void emit(AgentCallbackContext ctx, EdpaEventType type, Map<String, Object> payload) {
        try {
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event", type.wireName());
            event.put("timestamp", System.currentTimeMillis());
            event.put("conversation_id", sessionId(ctx));
            event.putAll(payload);
            if ((type == EdpaEventType.TOOL_START || type == EdpaEventType.TOOL_END)
                    && ctx.getInputs() instanceof ToolCallInputs inputs
                    && (ToolCall.class.cast(inputs.getToolCall())) != null) {
                String callId = (ToolCall.class.cast(inputs.getToolCall())).getId();
                if (callId != null && !callId.isBlank()) {
                    event.put("tool_call_id", callId);
                }
            }

            // 对齐 Python agent.py L71-77: [EDPAgent] stream payload 含 content 截断预览（脱敏）
            String contentPreview = desensitizeSensitiveFields(
                    abbreviate(String.valueOf(payload.getOrDefault("content", "")), 120));
            LOGGER.info("[EDPAgent] stream payload [{}]: {}", type.wireName(), contentPreview);
            ctx.getSession().writeStream(new OutputSchema("custom", 0, event));
        } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException
                | NullPointerException | ClassCastException e) {
            // Presentation failure must not escape, roll back a claim, or trigger a replay.
            LOGGER.warn("[EDPA-DIAG] event={} errorCategory=STREAM_WRITE_FAILED", type.wireName());
        }
    }

    private static String abbreviate(String text, int maxLen) {
        if (text == null || "null".equals(text)) {
            return "";
        }
        if (text.length() <= maxLen) {
            return text;
        }
        return text.substring(0, maxLen - 3) + "...";
    }

    /**
     * 对 JSON 字符串中的敏感字段自动脱敏：银行卡号保留前4后4位、用户姓名保留首字、会话ID/Cookie掩码。
     *
     * @param json the json value
     * @return the result
     */
    private static String desensitizeSensitiveFields(String json) {
        if (json == null || "null".equals(json) || json.isEmpty()) {
            return json;
        }

        // 银行卡号字段名匹配：保留前4后4位
        String result = json.replaceAll(
                "\"(bankCardNumber|payerCardNumber|payeeCardNumber|cardNum|cardNumber|bank_card_number)\""
                        + "\\s*:\\s*\"(\\d{4})\\d+(\\d{4})\"",
                "\"$1\":\"$2****$3\"");

        // 中国银联卡号数字模式匹配：以62开头的16-19位连续数字，覆盖所有银联BIN
        result = BANK_CARD_NUMBER_PATTERN.matcher(result)
                .replaceAll(m -> m.group(1).substring(0, 4) + "****" + m.group(1).substring(m.group(1).length() - 4));

        // 用户姓名：保留首字+掩码
        result = result.replaceAll(
                "\"(wap_userName|wap_realName|userName|realName|customerName)\"\\s*:\\s*\"([^\"]{1})[^\"]+\"",
                "\"$1\":\"$2***\"");

        // 会话ID：仅保留前8位
        result = result.replaceAll("\"(wap_sessionId|sessionId)\"\\s*:\\s*\"([^\"]{8})[^\"]+\"", "\"$1\":\"$2***\"");

        // Cookie列表：不打印完整值
        result = result.replaceAll("\"(wapbCookieList|cookieList|cookies)\"\\s*:\\s*\"[^\"]+\"", "\"$1\":\"***\"");
        return result;
    }
}
