/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

import static com.openjiuwen.da.testsupport.RailContexts.toolCall;
import static com.openjiuwen.da.testsupport.RailContexts.toolInputs;
import static com.openjiuwen.da.testsupport.RailContexts.withContext;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 会话 / 租户保留键只进本次执行：core 把 rail 改写的入参写回挂在历史上的 ToolCall，模型会照抄
 * __da_session / __da_tenant。
 *
 * <p>按 core AbilityManager 的顺序模拟一次调用：beforeToolCall 各 rail（DaToolContextRail 95 → 权限确认 90 →
 * DaReservedArgsRail 1）→ applyInputRewrites（入参写回 ToolCall）→ 执行 → afterToolCall。</p>
 *
 * @since 0.1.3
 */
class DaReservedArgsRailTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final DaToolContext CONTEXT = new DaToolContext("sess-real", "tenant-real", List.of());

    private final DaToolContextRail contextRail = new DaToolContextRail(Set.of());

    private final DaReservedArgsRail reservedRail = new DaReservedArgsRail();

    @Test
    void execution_getsRealSession_historyAndPermissionViewStayClean() throws Exception {
        String modelArgs = "{\"command\": \"echo hi\", \"timeout\": 30}";
        ToolCall call = ToolCall.builder().id("call_1").name("bash").arguments(modelArgs).build();
        AgentCallbackContext ctx = toolCtx(call);

        contextRail.beforeToolCall(ctx);
        Object seenByPermissionRail = toolInputs(ctx).getToolArgs();
        reservedRail.beforeToolCall(ctx);
        applyInputRewrites(ctx, call);
        Map<?, ?> executed = MAPPER.readValue(call.getArguments(), Map.class);
        afterExecution(ctx, call);

        assertThat(String.valueOf(seenByPermissionRail)).as("权限确认看到的入参").doesNotContain("__da_");
        assertThat(executed.get(DaToolContextRail.RESERVED_SESSION_KEY)).isEqualTo("sess-real");
        assertThat(executed.get(DaToolContextRail.RESERVED_TENANT_KEY)).isEqualTo("tenant-real");
        assertThat(call.getArguments()).as("历史里的入参原样恢复").isEqualTo(modelArgs);
    }

    @Test
    void modelSuppliedOtherSession_ignoredAndOverwrittenWithRealOne() throws Exception {
        String forged = "{\"content\":\"x\",\"__da_session\":\"sess-other\",\"__da_tenant\":\"tenant-other\"}";
        ToolCall call = ToolCall.builder().id("call_2").name("push_content").arguments(forged).build();
        AgentCallbackContext ctx = toolCtx(call);

        contextRail.beforeToolCall(ctx);
        Object seenByPermissionRail = toolInputs(ctx).getToolArgs();
        reservedRail.beforeToolCall(ctx);
        applyInputRewrites(ctx, call);
        Map<?, ?> executed = MAPPER.readValue(call.getArguments(), Map.class);
        afterExecution(ctx, call);

        assertThat(String.valueOf(seenByPermissionRail)).doesNotContain("sess-other").doesNotContain("__da_");
        assertThat(executed.get(DaToolContextRail.RESERVED_SESSION_KEY)).as("按真实会话执行").isEqualTo("sess-real");
        assertThat(executed.get(DaToolContextRail.RESERVED_TENANT_KEY)).isEqualTo("tenant-real");
        assertThat(call.getArguments()).as("伪造的键也不留在历史里").isEqualTo("{\"content\":\"x\"}");
    }

    @Test
    void noToolContext_forgedKeysDroppedNothingInjected() {
        ToolCall call = ToolCall.builder().id("call_3").name("push_content")
                .arguments("{\"content\":\"x\",\"__da_session\":\"sess-other\"}").build();
        AgentCallbackContext ctx = toolCall(call);

        contextRail.beforeToolCall(ctx);
        reservedRail.beforeToolCall(ctx);
        applyInputRewrites(ctx, call);

        assertThat(call.getArguments()).isEqualTo("{\"content\":\"x\"}");
    }

    @Test
    void toolException_historyStillRestored() {
        String modelArgs = "{\"path\":\"a.txt\"}";
        ToolCall call = ToolCall.builder().id("call_4").name("read_file").arguments(modelArgs).build();
        AgentCallbackContext ctx = toolCtx(call);

        contextRail.beforeToolCall(ctx);
        reservedRail.beforeToolCall(ctx);
        applyInputRewrites(ctx, call);
        reservedRail.onToolException(ctx);
        contextRail.onToolException(ctx);

        assertThat(call.getArguments()).isEqualTo(modelArgs);
    }

    @Test
    void afterToolCall_interleavedSameCallId_restoresEachOriginal() {
        String originalA = "{\"path\":\"a.txt\"}";
        String originalB = "{\"path\": \"b.txt\"}";
        ToolCall callA = ToolCall.builder().id("call_shared").name("read_file").arguments(originalA).build();
        ToolCall callB = ToolCall.builder().id("call_shared").name("read_file").arguments(originalB).build();
        AgentCallbackContext ctxA = toolCtx(callA);
        AgentCallbackContext ctxB = toolCtx(callB);

        contextRail.beforeToolCall(ctxA);
        reservedRail.beforeToolCall(ctxA);
        applyInputRewrites(ctxA, callA);
        contextRail.beforeToolCall(ctxB);
        reservedRail.beforeToolCall(ctxB);
        applyInputRewrites(ctxB, callB);
        afterExecution(ctxA, callA);
        afterExecution(ctxB, callB);

        assertThat(callA.getArguments()).isEqualTo(originalA);
        assertThat(callB.getArguments()).isEqualTo(originalB);
    }

    @Test
    void beforeModelCall_scrubsReservedKeysLeftInHistory() {
        ToolCall leaked = ToolCall.builder().id("call_5").name("sleep")
                .arguments("{\"duration\":1,\"__da_session\":\"sess-real\",\"__da_tenant\":\"default-user\"}").build();
        ToolCall clean = ToolCall.builder().id("call_6").name("sleep").arguments("{\"duration\": 2}").build();
        List<Object> messages = new ArrayList<>(List.of(new UserMessage("q"),
                AssistantMessage.builder().content("").toolCalls(List.of(leaked, clean)).build()));
        ModelCallInputs inputs = new ModelCallInputs();
        inputs.setMessages(messages);
        AgentCallbackContext ctx = AgentCallbackContext.builder().inputs(inputs).build();

        contextRail.beforeModelCall(ctx);

        assertThat(leaked.getArguments()).isEqualTo("{\"duration\":1}");
        assertThat(clean.getArguments()).as("没有保留键的原样不动").isEqualTo("{\"duration\": 2}");
    }

    @Test
    void withoutReserved_mapAndTextAndUntouched() {
        assertThat(DaReservedArgsRail.withoutReserved(Map.of("a", 1, "__da_tenant", "t"))).isEqualTo(Map.of("a", 1));
        Object same = Map.of("a", 1);
        assertThat(DaReservedArgsRail.withoutReserved(same)).isSameAs(same);
        assertThat(DaReservedArgsRail.withoutReserved("not json __da_session")).isEqualTo("not json __da_session");
        assertThat(DaReservedArgsRail.withoutReserved(null)).isNull();
    }

    // core newToolCallContext：入参初值取自 ToolCall，ToolCall 与历史里的是同一个对象
    private static AgentCallbackContext toolCtx(ToolCall call) {
        return withContext(toolCall(call), CONTEXT);
    }

    // core AbilityManager.applyInputRewrites
    private static void applyInputRewrites(AgentCallbackContext ctx, ToolCall call) {
        Object args = toolInputs(ctx).getToolArgs();
        call.setArguments(args instanceof String text ? text : String.valueOf(args));
    }

    // core executeAfterBeforeToolCall 执行后把 ToolCall 回填进入参，再跑 afterToolCall
    private void afterExecution(AgentCallbackContext ctx, ToolCall call) {
        toolInputs(ctx).setToolCall(call);
        toolInputs(ctx).setToolArgs(call.getArguments());
        contextRail.afterToolCall(ctx);
        reservedRail.afterToolCall(ctx);
    }
}
