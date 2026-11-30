/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.common.rails;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class StreamToolFailureTest {
    @Test
    void exceptionWithNoResultProducesFailedCorrelatedEventAndRedactsSecrets() {
        AgentSessionApi session = mock(AgentSessionApi.class);
        when(session.getSessionId()).thenReturn("tool-failure-test");
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolName("edit_file");
        inputs.setToolCall(ToolCall.builder().id("edit-1").name("edit_file").arguments("{}").build());
        AgentCallbackContext context = AgentCallbackContext.builder().session(session).inputs(inputs).build();
        context.setException(new IllegalArgumentException("path is required token=private-value"));
        Object owner = new Object();
        List<Map<String, Object>> events = new ArrayList<>();
        ResumedToolEvents.bind("tool-failure-test", owner, events::add);
        try {
            new JiuSwarmStreamEventRail().afterToolCall(context);
            assertThat(events).hasSize(1);
            assertThat(events.toString()).contains("edit-1", "success=false", "TOOL_EXECUTION_FAILED",
                    "path is required").doesNotContain("private-value");
        } finally {
            ResumedToolEvents.unbind("tool-failure-test", owner);
        }
    }
}
