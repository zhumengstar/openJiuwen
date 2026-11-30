/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 请求级工具上下文 Rail：解析、窗口置入与 KB 作用域条件展示。
 *
 * <p>三段职责（宿主侧 OpenAPI 上下文链路的运行时半段，建档半段在
 * DaAgentHandler.beforeTask）：</p>
 * <ul>
 * <li>beforeInvoke：按 InvokeInputs.conversationId 从 {@link DaToolContextRegistry}
 * 回查上下文，写入 ctx.extra 供本次 invoke 内各事件共享；</li>
 * <li>beforeToolCall/afterToolCall/onToolException：把上下文置入/清除
 * {@link DaToolContextHolder} 的线程窗口；core 0.1.17 起工具本体在另一线程执行，
 * 工具线程上由 DaToolContextHolder 按 core 会话 id 回查注册表兜底；模型自己传的保留键
 * （{@link #RESERVED_SESSION_KEY}）在这里去掉，真实值由 {@link DaReservedArgsRail} 在权限确认之后写入本次执行的入参，
 * 执行后从历史里恢复；</li>
 * <li>beforeModelCall：KB 作用域为空的请求按配置隐藏条件工具（平台侧
 * requiresKbScope 工具空作用域必 400，展示给模型只会制造废调用）；请求 scope.webSearch
 * 显式为 false 时隐藏联网工具；隐藏的工具被模型硬调时 beforeToolCall 直接回工具错误。</li>
 * </ul>
 *
 * <p>与 DaLoopGuardRail 的交互：条件过滤只做"移除"且对 tools=null（安全阀
 * 已停用工具）跳过，两 rail 任意顺序安全。装配纪律同循环护栏：
 * DaEngineConfiguration（单例路径）与 DaAgentFactory（per-Task 路径）都要挂载。</p>
 *
 * @since 0.1.1
 */
public class DaToolContextRail extends AgentRail {
    /**
     * ctx.extra 中 DaToolContext 的键（跨事件共享通道）。
     */
    public static final String EXTRA_KEY = "da.toolcontext";

    /**
     * 保留键：会话 id（#446 交叉机制——rail 注入工具入参，池线程可见）。
     */
    public static final String RESERVED_SESSION_KEY = "__da_session";

    /**
     * 保留键：租户 id（#446 交叉机制——rail 注入工具入参，池线程可见）。
     */
    public static final String RESERVED_TENANT_KEY = "__da_tenant";

    /**
     * 回调优先级（数值大者先执行；高于 core 权限中断 rail 的 90）。
     */
    static final int PRIORITY = 95;

    /** ctx.extra 里“本次调用是主会话（不是工作流成员 / 子 agent）”的标记键。 */
    static final String MAIN_KEY = "da.toolcontext.main";

    /**
     * core 跳过工具执行的标记键（AbilityManager 读取）。
     */
    static final String SKIP_TOOL_KEY = "_skip_tool";

    private static final Logger LOGGER = LoggerFactory.getLogger(DaToolContextRail.class);

    /** core AbilityManager.cancelledResult 的原文。 */
    private static final java.util.regex.Pattern CORE_CANCELLED =
            java.util.regex.Pattern.compile("\\[Interrupted] Tool '([^']*)' execution was cancelled by user\\.");

    private final Set<String> conditionalTools;
    private final Set<String> webTools;

    /**
     * 构造 Rail（不做联网开关收窄）。
     *
     * @param conditionalTools 无 KB 作用域时隐藏的工具名集（如 timeline_build，须已在元数据总表登记）
     */
    public DaToolContextRail(Set<String> conditionalTools) {
        this(conditionalTools, Set.of());
    }

    /**
     * 构造 Rail。
     *
     * @param conditionalTools 无 KB 作用域时隐藏的工具名集（如 timeline_build，须已在元数据总表登记）
     * @param webTools 联网开关关闭时隐藏的工具名集（DA 的 requiresWebScope 工具，tool-registry.ts:562）
     */
    public DaToolContextRail(Set<String> conditionalTools, Set<String> webTools) {
        this.conditionalTools = Set.copyOf(conditionalTools);
        this.webTools = Set.copyOf(webTools);
        // 先于 core 权限中断 rail（优先级 90）执行：权限宿主的场景钩子要按会话工作区判定路径
        setPriority(PRIORITY);
    }

    /**
     * 任务开始：回查上下文写入 ctx.extra。
     *
     * @param ctx 回调上下文（inputs 为 InvokeInputs 时提取 conversationId）
     */
    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        if (ctx.getInputs() instanceof InvokeInputs inputs) {
            DaToolContextRegistry.resolve(inputs.getConversationId()).ifPresent(context -> {
                ctx.getExtra().put(EXTRA_KEY, context);
                // 成员与子 agent 经别名共用上下文；追加消息只给主会话
                ctx.getExtra().put(MAIN_KEY, context.sessionId().equals(inputs.getConversationId()));
            });
        }
    }

    /**
     * 模型调用前：无 KB 作用域时隐藏条件工具、联网开关关闭时隐藏联网工具（tools 为 null
     * 表示已被安全阀停用，跳过；上下文缺失按展示处理——非 DA 链路不做收窄）。
     *
     * @param ctx 回调上下文
     */
    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        if (ctx.getInputs() instanceof ModelCallInputs modelInputs) {
            // 历史里不留会话 / 租户保留键（否则模型从第二次调用起照抄）
            int scrubbed = DaReservedArgsRail.scrubHistory(modelInputs.getMessages());
            if (scrubbed > 0) {
                LOGGER.info("tool context: removed reserved keys from {} tool call(s) in history", scrubbed);
            }
        }
        if (!(ctx.getInputs() instanceof ModelCallInputs inputs)
                || !(ctx.getExtra().get(EXTRA_KEY) instanceof DaToolContext context)) {
            return;
        }
        if (DaToolContextRegistry.isCancelled(context.sessionId())) {
            // 已取消：跳过这次模型调用直接收尾，会话占用随之释放
            ctx.requestForceFinish(java.util.Map.of("reason", "user_cancelled", "cancelled", true));
            return;
        }
        if (Boolean.TRUE.equals(ctx.getExtra().get(MAIN_KEY))) {
            injectSteering(inputs, context);
        }
        relabelCoreCancellations(inputs.getMessages());
        if (inputs.getTools() != null) {
            inputs.getTools().forEach(DaToolContextRail::completeTodoGetCard);
        }
        Set<String> hidden = hiddenFor(context);
        if (inputs.getTools() == null) {
            return;
        }
        applySessionToolView(inputs, context, hidden);
    }

    // 主会话收件箱里的追加消息写进本次模型请求
    private static void injectSteering(final ModelCallInputs inputs, final DaToolContext context) {
        for (String message : DaInjectionInbox.drain(context.sessionId())) {
            // 与 core 的 steering 同格式；写进本次请求，也写进上下文让后续轮次保留
            com.openjiuwen.core.foundation.llm.schema.UserMessage steering =
                    new com.openjiuwen.core.foundation.llm.schema.UserMessage("[STEERING] " + message);
            if (inputs.getModelContext() != null) {
                inputs.getModelContext().addMessages(steering).toCompletableFuture().join();
            }
            if (inputs.getMessages() != null) {
                inputs.getMessages().add(steering);
            }
        }
    }

    // 去掉隐藏工具、换成本会话的动态工具定义并把本会话建的排到末尾；清单有变化才写回
    private static void applySessionToolView(final ModelCallInputs inputs, final DaToolContext context,
            final Set<String> hidden) {
        // tool_create 建的同名工具各会话说明与入参不同：换成本会话的定义
        List<ToolInfo> visible = inputs.getTools().stream()
                .map(ToolInfo.class::cast)
                .filter(tool -> !hidden.contains(tool.getName()))
                .map(tool -> com.openjiuwen.da.tools.DaToolCreateTool.sessionView(tool, context.sessionId()))
                .toList();
        // 本会话建的动态工具排到清单末尾：新名字建好时本来就挂在末尾，和别的会话同名的却留在装配时的位置（模型建好后
        // 不去调用）。两种情况在模型看来一致
        List<ToolInfo> filtered = new ArrayList<>(visible.stream().filter(tool ->
                !com.openjiuwen.da.tools.DaToolCreateTool.isOwnedBy(tool.getName(), context.sessionId())).toList());
        filtered.addAll(visible.stream().filter(tool ->
                com.openjiuwen.da.tools.DaToolCreateTool.isOwnedBy(tool.getName(), context.sessionId())).toList());
        boolean isHiding = filtered.size() != inputs.getTools().size();
        boolean isChanged = isHiding;
        for (int i = 0; !isChanged && i < filtered.size(); i++) {
            isChanged = filtered.get(i) != inputs.getTools().get(i);
        }
        if (isHiding) {
            LOGGER.info("tool context: hiding tools {} (kbScope={}, webSearch={}, session={})",
                    hidden, context.hasKbScope(), context.webSearch(), context.sessionId());
        }
        if (isChanged) {
            inputs.setTools(new ArrayList<>(filtered));
        }
    }

    /**
     * 工具调用前：上下文置入 ThreadLocal 窗口（core 同线程随后执行工具）；对本会话隐藏的工具被模型硬调时
     * 不执行，直接回工具错误（先于权限中断 rail，不会因此弹确认）——联网开关关闭时不得联网；模型自己传的
     * 保留键一律去掉（真实值由 DaReservedArgsRail 在权限确认之后写入）。
     *
     * @param ctx 回调上下文
     */
    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        if (ctx.getInputs() instanceof ToolCallInputs rawInputs) {
            // 模型自己传的保留键一律不认（防伪造会话 / 租户），也不让它出现在权限确认的问句里；
            // 真实值由 DaReservedArgsRail 在权限确认之后、执行之前写入
            Object cleaned = DaReservedArgsRail.withoutReserved(rawInputs.getToolArgs());
            if (cleaned != rawInputs.getToolArgs()) {
                LOGGER.info("tool context: dropped reserved keys supplied by the model for {}",
                        rawInputs.getToolName());
                rawInputs.setToolArgs(cleaned);
            }
        }
        if (!(ctx.getExtra().get(EXTRA_KEY) instanceof DaToolContext context)) {
            return;
        }
        DaToolContextHolder.set(context);
        if (ctx.getInputs() instanceof ToolCallInputs inputs && hiddenFor(context).contains(inputs.getToolName())) {
            String reason = webTools.contains(inputs.getToolName()) && !context.webSearch()
                    ? "web search is turned off for this session" : conditionalTools.contains(inputs.getToolName())
                    ? "no knowledge base is in scope for this session" : "it was created in another session";
            String message = "Tool " + inputs.getToolName() + " is not available: " + reason
                    + "; do not call it again.";
            LOGGER.info("tool context: rejected hidden tool {} (session={})", inputs.getToolName(),
                    context.sessionId());
            ctx.getExtra().put(SKIP_TOOL_KEY, true);
            inputs.setToolResult(message);
            inputs.setToolMsg(new ToolMessage(message,
                    inputs.getToolCall() instanceof ToolCall call ? call.getId() : null, inputs.getToolName()));
        }
    }

    /**
     * core 把工具执行线程上的意外错误也报成“用户取消”：并行批次里某条调用的线程抛出 Error（如栈溢出）时结果槽为空，
     * AbilityManager 补上 cancelledResult 的原文。用户没有取消时改成真实情况，免得模型和用户误以为是用户中断。
     *
     * @param text 工具结果文本
     * @return 改写后的文本；不是 core 取消原文时原样返回
     */
    public static String truthfulCancelText(final String text) {
        java.util.regex.Matcher matcher = text == null ? null : CORE_CANCELLED.matcher(text.strip());
        if (matcher == null || !matcher.matches()) {
            return text;
        }
        return "Tool '" + matcher.group(1) + "' did not finish: it was stopped by an internal engine error, not "
                + "cancelled by the user, and whether it ran is unknown. Retry once if repeating it is safe; if it "
                + "fails again, take another approach (for long inline code, write it to a script file and run "
                + "that file).";
    }

    // 本轮（最后一条非 [STEERING] 用户消息之后）的 core“用户取消”工具结果改成真实情况；会话被取消时 beforeModelCall
    // 已直接收尾，走不到这里
    private static void relabelCoreCancellations(final List<Object> messages) {
        if (messages == null) {
            return;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            Object message = messages.get(i);
            if (message instanceof com.openjiuwen.core.foundation.llm.schema.UserMessage user
                    && !String.valueOf(user.getContent()).startsWith("[STEERING]")) {
                return;
            }
            if (message instanceof ToolMessage tool && tool.getContent() instanceof String text
                    && !truthfulCancelText(text).equals(text)) {
                ToolMessage truthful = new ToolMessage(truthfulCancelText(text), tool.getToolCallId());
                truthful.setName(tool.getName());
                messages.set(i, truthful);
            }
        }
    }

    // core 0.1.17 的 todo_get 卡片没声明参数，执行时却要 id（模型因此只传空对象）
    private static void completeTodoGetCard(final Object tool) {
        if (tool instanceof ToolInfo info && "todo_get".equals(info.getName()) && (info.getParameters() == null
                || !(info.getParameters().get("properties") instanceof java.util.Map<?, ?> props) || props.isEmpty())) {
            info.setDescription("Get one todo item by its id (the id given in todo_create).");
            info.setParameters(java.util.Map.of("type", "object", "properties", java.util.Map.of("id",
                    java.util.Map.of("type", "string", "description", "Task id")), "required", List.of("id")));
        }
    }

    private Set<String> hiddenFor(final DaToolContext context) {
        Set<String> hidden = new HashSet<>();
        if (!context.hasKbScope()) {
            hidden.addAll(conditionalTools);
        }
        if (!context.webSearch()) {
            hidden.addAll(webTools);
        }
        // tool_create 建的动态工具只给创建它的会话用
        hidden.addAll(com.openjiuwen.da.tools.DaToolCreateTool.foreignTools(context.sessionId()));
        return hidden;
    }

    /**
     * 工具调用后：清除 ThreadLocal 窗口。
     *
     * @param ctx 回调上下文
     */
    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        DaToolContextHolder.clear();
    }

    /**
     * 工具异常：同样清除 ThreadLocal 窗口。
     *
     * @param ctx 回调上下文
     */
    @Override
    public void onToolException(AgentCallbackContext ctx) {
        DaToolContextHolder.clear();
    }

    /**
     * 任务结束：销档注册表并兜底清窗口。
     *
     * @param ctx 回调上下文
     */
    @Override
    public void afterInvoke(AgentCallbackContext ctx) {
        if (ctx.getInputs() instanceof InvokeInputs inputs) {
            DaToolContextRegistry.unregister(inputs.getConversationId());
        }
        DaToolContextHolder.clear();
    }
}
