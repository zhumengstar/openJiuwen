/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

import static com.openjiuwen.da.testsupport.RailContexts.toolCall;
import static com.openjiuwen.da.testsupport.RailContexts.toolInputs;
import static com.openjiuwen.da.testsupport.RailContexts.withContext;
import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * DaToolContextRail 单元测试：上下文解析/窗口置入/条件展示/生命周期清理。
 *
 * @since 0.1.1
 */
class DaToolContextRailTest {
    private static final String CONVERSATION_ID = "session-1";
    private static final DaToolContext CONTEXT =
            new DaToolContext(CONVERSATION_ID, "tenant-a", List.of("kb-1"));
    private static final DaToolContext NO_SCOPE_CONTEXT =
            new DaToolContext(CONVERSATION_ID, "tenant-a", List.of());

    private final DaToolContextRail rail = new DaToolContextRail(Set.of("timeline_build", "reprocess_document"));

    @AfterEach
    void tearDown() {
        DaToolContextHolder.clear();
        DaToolContextRegistry.unregister(CONVERSATION_ID);
    }

    @Test
    void beforeInvoke_registeredContext_writtenToExtra() {
        DaToolContextRegistry.register(CONTEXT);
        AgentCallbackContext ctx = invokeCtx();

        rail.beforeInvoke(ctx);

        assertThat(ctx.getExtra().get(DaToolContextRail.EXTRA_KEY)).isEqualTo(CONTEXT);
    }

    @Test
    void beforeInvoke_unregisteredContext_extraStaysEmpty() {
        AgentCallbackContext ctx = invokeCtx();

        rail.beforeInvoke(ctx);

        assertThat(ctx.getExtra()).doesNotContainKey(DaToolContextRail.EXTRA_KEY);
    }

    @Test
    void toolCallWindow_contextPresent_holderSetThenCleared() {
        DaToolContextRegistry.register(CONTEXT);
        AgentCallbackContext ctx = invokeCtx();
        rail.beforeInvoke(ctx);

        rail.beforeToolCall(ctx);
        assertThat(DaToolContextHolder.get()).contains(CONTEXT);

        rail.afterToolCall(ctx);
        assertThat(DaToolContextHolder.get()).isEmpty();
    }

    @Test
    void toolCallWindow_toolException_holderCleared() {
        DaToolContextRegistry.register(CONTEXT);
        AgentCallbackContext ctx = invokeCtx();
        rail.beforeInvoke(ctx);
        rail.beforeToolCall(ctx);

        rail.onToolException(ctx);

        assertThat(DaToolContextHolder.get()).isEmpty();
    }

    @Test
    void afterInvoke_registeredContext_unregistered() {
        DaToolContextRegistry.register(CONTEXT);
        AgentCallbackContext ctx = invokeCtx();

        rail.afterInvoke(ctx);

        assertThat(DaToolContextRegistry.resolve(CONVERSATION_ID)).isEmpty();
    }

    @Test
    void beforeModelCall_noKbScope_conditionalToolsHidden() {
        ModelCallInputs inputs = modelInputs(List.of(tool("kb_search"), tool("timeline_build"), tool("think")));
        AgentCallbackContext ctx = modelCtx(NO_SCOPE_CONTEXT, inputs);

        rail.beforeModelCall(ctx);

        assertThat(inputs.getTools()).extracting(value -> (ToolInfo.class.cast(value)).getName())
                .containsExactly("kb_search", "think");
    }

    @Test
    void beforeModelCall_hasKbScope_toolsUntouched() {
        ModelCallInputs inputs = modelInputs(List.of(tool("kb_search"), tool("timeline_build")));
        AgentCallbackContext ctx = modelCtx(CONTEXT, inputs);

        rail.beforeModelCall(ctx);

        assertThat(inputs.getTools()).hasSize(2);
    }

    @Test
    void beforeModelCall_toolsNullSafetyValve_noOp() {
        ModelCallInputs inputs = new ModelCallInputs();
        inputs.setTools(null);
        AgentCallbackContext ctx = AgentCallbackContext.builder().inputs(inputs).build();
        ctx.getExtra().put(DaToolContextRail.EXTRA_KEY, NO_SCOPE_CONTEXT);

        rail.beforeModelCall(ctx);

        assertThat(inputs.getTools()).isNull();
    }

    @Test
    void beforeModelCall_contextAbsent_toolsUntouched() {
        ModelCallInputs inputs = modelInputs(List.of(tool("timeline_build")));
        AgentCallbackContext ctx = modelCtx(null, inputs);

        rail.beforeModelCall(ctx);

        assertThat(inputs.getTools()).hasSize(1);
    }

    @Test
    void beforeModelCall_webSearchOff_webToolsHidden() {
        DaToolContextRail webRail = new DaToolContextRail(Set.of("kb_search"), Set.of("web_search", "wikipedia"));
        DaToolContext webOff = new DaToolContext(CONVERSATION_ID, "tenant-a", List.of("kb-1"), false);
        ModelCallInputs inputs = modelInputs(List.of(tool("kb_search"), tool("web_search"), tool("pdf_read")));
        AgentCallbackContext ctx = modelCtx(webOff, inputs);

        webRail.beforeModelCall(ctx);

        assertThat(inputs.getTools()).extracting(value -> (ToolInfo.class.cast(value)).getName())
                .containsExactly("kb_search", "pdf_read");
    }

    @Test
    void beforeModelCall_webSearchOffAndNoKbScope_bothGroupsHidden() {
        DaToolContextRail webRail = new DaToolContextRail(Set.of("kb_search"), Set.of("web_search"));
        DaToolContext bothOff = new DaToolContext(CONVERSATION_ID, "tenant-a", List.of(), false);
        ModelCallInputs inputs = modelInputs(List.of(tool("kb_search"), tool("web_search"), tool("read_file")));
        AgentCallbackContext ctx = modelCtx(bothOff, inputs);

        webRail.beforeModelCall(ctx);

        assertThat(inputs.getTools()).extracting(value -> (ToolInfo.class.cast(value)).getName())
                .containsExactly("read_file");
    }

    @Test
    void beforeModelCall_webSearchDefaultOn_webToolsKept() {
        DaToolContextRail webRail = new DaToolContextRail(Set.of(), Set.of("web_search"));
        ModelCallInputs inputs = modelInputs(List.of(tool("web_search")));
        AgentCallbackContext ctx = modelCtx(CONTEXT, inputs);

        webRail.beforeModelCall(ctx);

        assertThat(inputs.getTools()).hasSize(1);
    }

    @Test
    void beforeModelCall_queuedInjection_addedForMainConversationOnly() {
        // 权限确认续跑后追加的消息必须送达主会话，且成员不得读取
        DaToolContextRegistry.register(CONTEXT);
        DaToolContextRegistry.registerAlias(CONVERSATION_ID + "#member-a", CONTEXT);
        DaInjectionInbox.offer(CONVERSATION_ID, "改成只看 2025 年");
        AgentCallbackContext member = invokeCtx(CONVERSATION_ID + "#member-a");
        rail.beforeInvoke(member);
        ModelCallInputs memberInputs = modelInputs(List.of(tool("kb_search")));
        memberInputs.setMessages(new ArrayList<>());
        member.setInputs(memberInputs);
        rail.beforeModelCall(member);
        assertThat(memberInputs.getMessages()).as("成员不抢主会话的追加消息").isEmpty();

        AgentCallbackContext main = invokeCtx();
        rail.beforeInvoke(main);
        ModelCallInputs inputs = modelInputs(List.of(tool("kb_search")));
        inputs.setMessages(new ArrayList<>());
        main.setInputs(inputs);
        rail.beforeModelCall(main);
        assertThat(inputs.getMessages()).hasSize(1);
        assertThat(String.valueOf(asUserMessage(inputs.getMessages().get(0)).getContent()))
                .isEqualTo("[STEERING] 改成只看 2025 年");
        assertThat(DaInjectionInbox.drain(CONVERSATION_ID)).isEmpty();
        DaToolContextRegistry.unregister(CONVERSATION_ID + "#member-a");
    }

    @Test
    void beforeModelCall_todoGetWithoutParams_cardCompletedWithId() {
        // core 卡片未声明 id 时，即使模型传空对象也必须补齐必填约束
        ToolInfo todoGet = tool("todo_get");
        todoGet.setParameters(Map.of("type", "object", "properties", Map.of()));
        AgentCallbackContext ctx = modelCtx(CONTEXT, modelInputs(List.of(todoGet)));

        rail.beforeModelCall(ctx);

        assertThat(todoGet.getParameters()).containsEntry("required", List.of("id"));
        assertThat(String.valueOf(todoGet.getParameters().get("properties"))).contains("id");
    }

    @Test
    void beforeModelCall_cancelledSession_forceFinishRequested() {
        // 取消后会话不得再启动下一次模型调用
        DaToolContextRegistry.register(CONTEXT);
        DaToolContextRegistry.markCancelled(CONVERSATION_ID);
        AgentCallbackContext ctx = modelCtx(CONTEXT, modelInputs(List.of(tool("kb_search"))));

        rail.beforeModelCall(ctx);

        assertThat(ctx.hasForceFinishRequest()).isTrue();
    }

    @Test
    void beforeModelCall_coreCancelTextInCurrentTurn_relabeled() {
        // 工具线程上的栈溢出不得被翻译成用户取消，避免模型误判命令中断原因
        String coreText = "[Interrupted] Tool 'bash' execution was cancelled by user.";
        ModelCallInputs inputs = modelInputs(List.of(tool("bash")));
        inputs.setMessages(new ArrayList<>(List.of(
                new UserMessage("上一轮问题"), new ToolMessage(coreText, "call_old"),
                new UserMessage("本轮问题"), new ToolMessage(coreText, "call_new"))));

        rail.beforeModelCall(modelCtx(CONTEXT, inputs));

        ToolMessage current = asToolMessage(inputs.getMessages().get(3));
        assertThat(String.valueOf(current.getContent())).contains("internal engine error")
                .contains("not cancelled by the user");
        assertThat(current.getToolCallId()).isEqualTo("call_new");
        assertThat(String.valueOf(asToolMessage(inputs.getMessages().get(1)).getContent()))
                .as("上一轮的不动（可能是用户真取消的）").isEqualTo(coreText);
    }

    @Test
    void truthfulCancelText_otherToolOutputsUntouched() {
        assertThat(DaToolContextRail.truthfulCancelText("{\"ok\":true}")).isEqualTo("{\"ok\":true}");
        assertThat(DaToolContextRail.truthfulCancelText(
                "cancelled by user; the command may keep running until its timeout"))
                .as("DA 自己的取消回复原样").isEqualTo("cancelled by user; the command may keep running until its timeout");
        assertThat(List.of(DaToolContextRail.truthfulCancelText(
                "[Interrupted] Tool 'bash' execution was cancelled by user.")))
                .allMatch(text -> text.startsWith("Tool 'bash' did not finish"));
    }

    private static UserMessage asUserMessage(Object value) {
        if (value instanceof UserMessage message) {
            return message;
        }
        throw new AssertionError("expected UserMessage but was: " + value);
    }

    private static ToolMessage asToolMessage(Object value) {
        if (value instanceof ToolMessage message) {
            return message;
        }
        throw new AssertionError("expected ToolMessage but was: " + value);
    }

    private static AgentCallbackContext invokeCtx() {
        return invokeCtx(CONVERSATION_ID);
    }

    private static AgentCallbackContext invokeCtx(String conversationId) {
        InvokeInputs inputs = new InvokeInputs();
        inputs.setConversationId(conversationId);
        inputs.setQuery("q");
        return AgentCallbackContext.builder()
                .inputs(inputs)
                .build();
    }

    private static AgentCallbackContext modelCtx(DaToolContext context, ModelCallInputs inputs) {
        AgentCallbackContext ctx = AgentCallbackContext.builder().inputs(inputs).build();
        if (context != null) {
            ctx.getExtra().put(DaToolContextRail.EXTRA_KEY, context);
        }
        return ctx;
    }

    private static ModelCallInputs modelInputs(List<ToolInfo> tools) {
        ModelCallInputs inputs = new ModelCallInputs();
        inputs.setTools(new ArrayList<>(tools));
        return inputs;
    }

    private static ToolInfo tool(String name) {
        ToolInfo info = new ToolInfo();
        info.setName(name);
        return info;
    }

    @Test
    void beforeToolCall_noContextInExtra_holderStaysEmpty() {
        AgentCallbackContext ctx = AgentCallbackContext.builder().inputs(new ToolCallInputs()).build();

        rail.beforeToolCall(ctx);

        assertThat(DaToolContextHolder.get()).isEmpty();
    }

    @Test
    void beforeToolCall_hiddenToolCalledAnyway_skippedWithToolError() {
        DaToolContextRail webRail = new DaToolContextRail(Set.of("kb_search"), Set.of("web_search"));
        AgentCallbackContext webOff = withContext(toolCall("web_search", null, null),
                new DaToolContext(CONVERSATION_ID, "tenant-a", List.of("kb-1"), false));
        AgentCallbackContext noKb = withContext(toolCall("kb_search", null, null), NO_SCOPE_CONTEXT);

        webRail.beforeToolCall(webOff);
        webRail.beforeToolCall(noKb);

        assertThat(webOff.getExtra()).containsEntry(DaToolContextRail.SKIP_TOOL_KEY, true);
        assertThat(String.valueOf(toolInputs(webOff).getToolResult())).contains("web search is turned off");
        assertThat(String.valueOf(toolInputs(noKb).getToolResult())).contains("no knowledge base is in scope");
    }

    @Test
    void beforeToolCall_visibleTool_notSkipped() {
        DaToolContextRail webRail = new DaToolContextRail(Set.of("kb_search"), Set.of("web_search"));
        AgentCallbackContext ctx = withContext(toolCall("web_search", null, null), CONTEXT);

        webRail.beforeToolCall(ctx);

        assertThat(ctx.getExtra()).doesNotContainKey(DaToolContextRail.SKIP_TOOL_KEY);
        assertThat(DaToolContextHolder.get()).contains(CONTEXT);
    }
}
