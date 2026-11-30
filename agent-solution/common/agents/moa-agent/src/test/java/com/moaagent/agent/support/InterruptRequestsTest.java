/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptionState;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.harness.rails.interrupt.InterruptRailSupport;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * Keeps business receipt matching stricter than Core's generic raw-input fallback.
 *
 * @since 0.1.0
 */
class InterruptRequestsTest {
    private static final String RAIL_ID = "business-rail";

    @Test
    void unmatchedCallMapIsNotInterpretedAsBusinessResult() {
        var context = context(Map.of("other-call", "result"));
        var call = call();
        ToolInterruptionState.railState(context).getPendingRailIds().put(call.getId(), RAIL_ID);

        assertThat(InterruptRailSupport.userInput(context, call, RAIL_ID))
                .contains(Map.of("other-call", "result"));
        assertThat(InterruptRequests.userInput(context, call, RAIL_ID)).isEmpty();
    }

    @Test
    void explicitCallMappingWinsOverUnrelatedRawMetadata() {
        var input = new InteractiveInput(Map.of("metadata", "not a receipt"));
        input.setUserInputs(Map.of("other-call", "other result"));
        var context = context(input);
        assertThat(InterruptRequests.userInput(context, call(), RAIL_ID)).isEmpty();

        input.setUserInputs(Map.of("call", "matched result"));
        assertThat(InterruptRequests.userInput(context, call(), RAIL_ID)).contains("matched result");
    }

    @Test
    void scalarResponseRequiresOwningPendingRail() {
        var context = context("confirmed");
        assertThat(InterruptRequests.userInput(context, call(), RAIL_ID)).isEmpty();
        ToolInterruptionState.railState(context).getPendingRailIds().put("call", "another-rail");
        assertThat(InterruptRequests.userInput(context, call(), RAIL_ID)).isEmpty();
        ToolInterruptionState.railState(context).getPendingRailIds().put("call", RAIL_ID);
        assertThat(InterruptRequests.userInput(context, call(), RAIL_ID)).contains("confirmed");
    }

    @Test
    void explicitRawObjectRetainsNativeInputSemantics() {
        var payload = Map.of("approved", true);
        var context = context(new InteractiveInput(payload));
        assertThat(InterruptRequests.userInput(context, call(), RAIL_ID)).contains(payload);
    }

    @Test
    void matchedMapStillRespectsNativePendingRailOwnership() {
        var context = context(Map.of("call", "confirmed"));
        ToolInterruptionState.railState(context).getPendingRailIds().put("call", "another-rail");
        assertThat(InterruptRequests.userInput(context, call(), RAIL_ID)).isEmpty();
    }

    private static AgentCallbackContext context(Object input) {
        var context = new AgentCallbackContext(null);
        context.getExtra().put(InterruptConstants.RESUME_USER_INPUT_KEY, input);
        return context;
    }

    private static ToolCall call() {
        return ToolCall.builder().id("call").name("execute").build();
    }
}
