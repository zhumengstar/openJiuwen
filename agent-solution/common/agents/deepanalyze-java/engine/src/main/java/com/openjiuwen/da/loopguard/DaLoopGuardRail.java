/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.loopguard;

import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.da.tools.DaJson;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * DA 循环收敛护栏（装配层 overlay rail，DA agent-runner.ts 循环治理策略迁移）。
 *
 * <p>职责边界（FEAT-057"停滞信号检测划层"约定）：本 rail 只含<b>信号检测与提示</b>——
 * 检索饱和、同工具连调、工具交替循环、单工具占比、探索无产出，命中后经
 * {@code pushSteering} 注入 DA 同源话术（只提示不硬砍）；保底轮次/检查点机制是 core
 * 弹性预算的核心语义，本 rail 不实现（防 core 落地后重复治理）。</p>
 *
 * <p><b>过渡安全阀</b>：core 弹性预算安全阀（到限强制收尾+交卷轮）落地前的临时兜底——
 * 最后一轮模型调用前停用工具并把"立即作答"指令直接写入本次 messages（pushSteering
 * 要到下一轮才注入，最后一轮没有下一轮）。<b>退役约定：core 安全阀发布后本阀删除</b>。
 * 残余风险：最后一轮模型仍文本形态输出 tool_calls 时，core 硬截断语义不变（与 DA TS 一致），
 * 真保底需 core 弹性预算。</p>
 *
 * <p>与 react-rails StagnationDetectionRail 的关系：不重复挂载——该 rail 判定输出重复/
 * 工具序列循环（序列指纹），本 rail 判定结果内容重叠与 DA 特有占比/探索信号，话术体系
 * 与 DA 前端联调口径一致，二者任选其一。</p>
 *
 * <p>状态纪律：per-invocation 状态以会话 id 键控（取不到会话时回落 ctx 身份），
 * beforeInvoke 建档、afterInvoke 销毁；同一会话内循环串行，跨会话经 synchronized map 保护。
 * 检测路径无模型调用、无 IO。</p>
 *
 * @since 0.1.1
 */
public class DaLoopGuardRail extends AgentRail {
    /**
     * 过渡安全阀指令（最后一轮直接写入 messages，不走 steering 队列）。
     */
    public static final String SAFETY_VALVE_INSTRUCTION = "[系统干预] 已到最后一轮，工具已停用。"
            + "必须基于已获得的信息立即给出最终答案，不得再尝试调用工具；"
            + "信息不足的部分坦诚说明即可。";

    private static final Logger LOGGER = LoggerFactory.getLogger(DaLoopGuardRail.class);

    private static final Set<String> DEFAULT_SEARCH_TOOLS = Set.of("kb_search", "web_search", "doc_grep", "expand");
    private static final Set<String> DEFAULT_PRODUCTION_TOOLS = Set.of("write_file", "edit_file", "push_content");

    private final Set<String> searchTools;
    private final Set<String> productionTools;
    private final Map<Object, GuardState> states = Collections.synchronizedMap(new HashMap<>());

    /**
     * 以 DA 默认工具集构造（检索类：kb_search/web_search/doc_grep/expand；
     * 产出类：write_file/edit_file/push_content）。
     */
    public DaLoopGuardRail() {
        this(DEFAULT_SEARCH_TOOLS, DEFAULT_PRODUCTION_TOOLS);
    }

    /**
     * 以指定工具集构造（测试与宿主定制用）。
     *
     * @param searchTools 检索类工具名集（饱和判定输入面）
     * @param productionTools 产出类工具名集（探索/产出平衡判定输入面）
     */
    public DaLoopGuardRail(Set<String> searchTools, Set<String> productionTools) {
        this.searchTools = Set.copyOf(searchTools);
        this.productionTools = Set.copyOf(productionTools);
    }

    /**
     * 任务开始建档。
     *
     * @param ctx 回调上下文（per-invocation 身份键）
     */
    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        synchronized (states) {
            states.put(keyOf(ctx), new GuardState(searchTools, productionTools));
        }
    }

    /**
     * 模型调用前：轮次结算与探索提示（steering 通道），最后一轮执行过渡安全阀
     * （停用工具 + 指令直写本次 messages）。
     *
     * @param ctx 回调上下文（inputs 为 ModelCallInputs 时安全阀生效）
     */
    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        GuardState state = stateOf(ctx);
        state.startTurn().ifPresent(hint -> {
            LOGGER.info("loop guard steering hint injected: {}", abbreviate(hint));
            // 直接附在本次请求上：经 steering 队列时，本轮模型直接作答也会因“有待处理 steering”再跑一轮，
            // 最后一轮就以“达到最大轮数”失败
            if (ctx.getInputs() instanceof ModelCallInputs inputs) {
                inputs.getMessages().add(new UserMessage("[STEERING] " + hint));
            } else {
                ctx.pushSteering(hint);
            }
        });
        if (ctx.getRemainingIterations() == 0 && ctx.getInputs() instanceof ModelCallInputs inputs) {
            inputs.setTools(null);
            inputs.getMessages().add(new UserMessage(SAFETY_VALVE_INSTRUCTION));
            LOGGER.info("loop guard safety valve fired: last iteration, tools disabled");
        }
    }

    /**
     * 工具调用后：记录计数与检索结果，命中停滞信号时经 steering 注入提示。
     *
     * @param ctx 回调上下文（inputs 为 ToolCallInputs 时提取工具名与结果）
     */
    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs toolInputs)) {
            return;
        }
        // 按结果数据提取检索键：ToolOutput 取 data；DaToolResultJsonRail（110）先跑时结果已是 JSON 文本，解析回结构
        Object result = toolInputs.getToolResult() instanceof com.openjiuwen.harness.tools.ToolOutput output
                ? output.getData() : parsedJson(toolInputs.getToolResult());
        stateOf(ctx).onToolCall(toolInputs.getToolName(), result).ifPresent(hint -> {
            LOGGER.info("loop guard steering hint injected: {}", abbreviate(hint));
            ctx.pushSteering(hint);
        });
    }

    /**
     * 任务结束销毁状态。
     *
     * @param ctx 回调上下文
     */
    @Override
    public void afterInvoke(AgentCallbackContext ctx) {
        synchronized (states) {
            states.remove(keyOf(ctx));
        }
    }

    /**
     * 当前跟踪的任务数（观测与测试用）。
     *
     * @return 在跟踪的 invocation 数
     */
    public int trackedInvocationCount() {
        synchronized (states) {
            return states.size();
        }
    }

    private GuardState stateOf(AgentCallbackContext ctx) {
        synchronized (states) {
            return states.computeIfAbsent(keyOf(ctx), key -> new GuardState(searchTools, productionTools));
        }
    }

    /**
     * 状态键：优先取会话 id（core 0.1.17 起每次回调各建一个 ctx，按 ctx 身份键控会让计数每次归零；
     * DA 同会话任务串行，会话 id 即一次 invoke 的稳定身份），取不到时回落 ctx 身份。
     *
     * @param ctx 回调上下文
     * @return 状态键
     */
    private static Object keyOf(AgentCallbackContext ctx) {
        if (ctx.getSession() != null && ctx.getSession().getSessionId() != null
                && !ctx.getSession().getSessionId().isBlank()) {
            return ctx.getSession().getSessionId();
        }
        if (ctx.getInputs() instanceof InvokeInputs inputs && inputs.getConversationId() != null
                && !inputs.getConversationId().isBlank()) {
            return inputs.getConversationId();
        }
        return ctx;
    }

    private static Object parsedJson(Object result) {
        if (result instanceof String text && (text.startsWith("{") || text.startsWith("["))) {
            return DaJson.parse(text).orElse(result);
        }
        return result;
    }

    private static String abbreviate(String hint) {
        return hint.length() <= 60 ? hint : hint.substring(0, 60) + "...";
    }

    /**
     * 读取指定上下文的状态（测试探针）。
     *
     * @param ctx 回调上下文
     * @return 护栏状态（未建档为空）
     */
    Optional<GuardState> stateForTest(AgentCallbackContext ctx) {
        synchronized (states) {
            return Optional.ofNullable(states.get(keyOf(ctx)));
        }
    }
}
