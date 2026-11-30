/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import static com.openjiuwen.agents.reactrails.toolkit.ToolCallContexts.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;

/**
 * NonStreamingToolEventsRail: chunks only for non-streaming runs, in the core's lifecycle shape.
 */
class NonStreamingToolEventsRailTest {
    private static final String ECHO_ARGS = "{\"command\":\"echo hi\"}";

    @Test
    void nonStreamingRunWritesToolCallAndResultChunks() {
        AgentSessionApi session = mock(AgentSessionApi.class);
        AgentCallbackContext ctx = toolCall(null, session, "bash", ECHO_ARGS);
        NonStreamingToolEventsRail rail = new NonStreamingToolEventsRail();

        rail.beforeToolCall(ctx);
        assertThat(ctx.getInputs()).isInstanceOfSatisfying(ToolCallInputs.class, inputs -> {
            inputs.setToolResult(ToolOutput.builder().success(true).data("x").build());
            inputs.setToolMsg(new ToolMessage("echo-out", ToolCallContexts.CALL_ID, "bash"));
        });
        rail.afterToolCall(ctx);

        ArgumentCaptor<OutputSchema> chunks = ArgumentCaptor.forClass(OutputSchema.class);
        verify(session, org.mockito.Mockito.times(2)).writeStream(chunks.capture());
        List<OutputSchema> written = chunks.getAllValues();
        assertThat(written.get(0).getType()).isEqualTo("tool_call");
        Map<?, ?> call = (Map<?, ?>) written.get(0).getPayload();
        assertThat(call.get("tool_call_id")).isEqualTo(ToolCallContexts.CALL_ID);
        assertThat(call.get("arguments")).isEqualTo(ECHO_ARGS);
        assertThat(written.get(1).getType()).isEqualTo("tool_result");
        Map<?, ?> result = (Map<?, ?>) written.get(1).getPayload();
        assertThat(result.get("status")).isEqualTo("completed");
        assertThat(result.get("result")).isEqualTo("echo-out");
    }

    @Test
    void streamingRunLeftToCore() {
        AgentSessionApi session = mock(AgentSessionApi.class);
        AgentCallbackContext ctx = toolCall(null, session, "bash", ECHO_ARGS);
        ctx.getExtra().put("_streaming", true);

        new NonStreamingToolEventsRail().beforeToolCall(ctx);

        verify(session, never()).writeStream(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void callInterruptedBeforeItRunsWritesNoOrphanResult() {
        AgentSessionApi session = mock(AgentSessionApi.class);
        AgentCallbackContext ctx = toolCall(null, session, "bash", ECHO_ARGS);

        // a permission interrupt stops the call before this rail's before-tool hook; the after-tool pass still comes
        new NonStreamingToolEventsRail().afterToolCall(ctx);

        verify(session, never()).writeStream(org.mockito.ArgumentMatchers.any());
    }
}
