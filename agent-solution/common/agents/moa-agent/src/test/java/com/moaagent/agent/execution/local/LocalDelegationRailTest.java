/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.execution.local;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.moaagent.agent.support.AgentSessions;
import com.moaagent.agent.support.InterruptRequests;
import com.moaagent.agent.support.Json;
import com.moaagent.support.TestInputs;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.interaction.InteractionOutput;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.interrupt.ToolCallInterruptRequest;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * 验证本地委派中断标识的转换与恢复。
 *
 * @since 0.1.0
 */
class LocalDelegationRailTest {
    private final LocalDelegationRail rail = new LocalDelegationRail();

    @Test
    void decodesResumeWithoutMutatingInputOrCopyingRequestSnapshot() {
        InteractiveInput original = new InteractiveInput();
        String external = LocalDelegationIds.external("parent", "child");
        original.setUserInputs(Map.of(external, "answer", "ordinary", "plain"));
        var inputs = TestInputs.invoke(original, null, null);
        var context = context(inputs, Map.of("messages", List.of(
                Map.of("role", "user", "content", "old"),
                Map.of("role", "user", "content", "latest"),
                Map.of("role", "assistant", "content", "assistant")),
                "metadata", Map.of("secret", "private")));
        rail.beforeInvoke(context);
        if (!(inputs.getQuery() instanceof InteractiveInput resumed)) {
            throw new AssertionError("Expected interactive resume input");
        }
        assertThat(resumed.getUserInputs()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "parent", Map.of(LocalDelegationIds.CHILD_CALL, "child", "answer", "answer"),
                "ordinary", "plain"));
        assertThat(resumed.getRawInputs()).isNull();
        assertThat(original.getUserInputs()).containsKey(external).doesNotContainKey("parent");
        assertThat(original.getRawInputs()).isNull();
        assertThat(Json.write(resumed)).doesNotContain("private");
    }

    @Test
    void duplicateOrInvalidResumeCredentialsAreRejected() {
        for (Map<String, Object> values : List.of(
                Map.<String, Object>of("parent", "plain", LocalDelegationIds.external("parent", "child"), "answer"),
                Map.<String, Object>of(LocalDelegationIds.PREFIX + "invalid", "answer"))) {
            var original = new InteractiveInput();
            original.setUserInputs(values);
            var inputs = TestInputs.invoke(original, null, null);
            assertThatThrownBy(() -> rail.beforeInvoke(context(inputs, Map.of())))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void requestSnapshotsAreIsolatedAndPlainQueryIsUnchanged() {
        for (String query : List.of("first", "second")) {
            var original = new InteractiveInput();
            original.setUserInputs(Map.of("call", "answer"));
            var inputs = TestInputs.invoke(original, null, null);
            rail.beforeInvoke(context(inputs, Map.of("messages", List.of(Map.of("role", "user", "content", query)))));
            assertThat(inputs.getQuery()).isInstanceOfSatisfying(InteractiveInput.class,
                    resumed -> assertThat(resumed.getRawInputs()).isNull());
        }
        var plain = TestInputs.invoke("query", null, null);
        rail.beforeInvoke(context(plain, Map.of()));
        assertThat(plain.getQuery()).isEqualTo("query");
    }

    @Test
    void externalizesOnlyLocalInterruptResults() {
        var request = InterruptRequests.create("question", Map.of(
                LocalDelegationIds.LOCAL_CONTEXT, true, LocalDelegationIds.CHILD_CALL, "child"), Map.of(), "");
        var call = ToolCall.builder().id("parent").name("stage_execute_next").arguments("{}").build();
        var local = ToolCallInterruptRequest.fromToolCall(request, call);
        var ordinary = ToolCallInterruptRequest.fromToolCall(new InterruptRequest(), call);
        var inputs = TestInputs.invoke(null, null, Map.of("state", List.of(
                new OutputSchema("__interaction__", 0, new InteractionOutput("parent", local)),
                new OutputSchema("__interaction__", 1, new InteractionOutput("parent", ordinary)))));
        var context = context(inputs, Map.of());
        rail.afterInvoke(context);
        rail.afterInvoke(context);
        assertThat(local.getToolCallId()).isEqualTo(LocalDelegationIds.external("parent", "child"));
        assertThat(ordinary.getToolCallId()).isEqualTo("parent");
        assertThat(call.getId()).isEqualTo("parent");
        assertThat(request.getExtraFields()).containsEntry(LocalDelegationIds.CHILD_CALL, "child");
    }

    private static AgentCallbackContext context(InvokeInputs inputs, Map<String, Object> snapshot) {
        var session = AgentSessions.create("request-rail", Map.of("runtime.request_context", Json.write(snapshot)),
                AgentCard.builder().id("request-rail").build(), List.of());
        return AgentCallbackContext.builder().session(session).inputs(inputs).build();
    }
}
