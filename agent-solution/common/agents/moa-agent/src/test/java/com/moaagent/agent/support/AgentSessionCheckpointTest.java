/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgentSession;
import com.openjiuwen.service.adapters.agentcore.ext.context.ResponseMetadataAccessor;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Separates persisted business state from the environment of each new request. */
class AgentSessionCheckpointTest {
    @Test
    void bindingUnsupportedSessionFailsInsteadOfDroppingContext() {
        var session = mock(AgentSessionApi.class);
        assertThatThrownBy(() -> AgentSessions.bind(session, "interaction", new Object()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Session does not support request environment binding");
    }

    @Test
    void deepSessionBindingMergesIntoCoreEnvironmentWithoutDuplicatingIt() {
        var session = new DeepAgentSession("binding-" + UUID.randomUUID(),
                Map.of("requestToken", "current", "retained", true), null);
        var listener = new Object();
        AgentSessions.bind(session, "interaction", listener);
        assertThat(AgentSessions.env(session, "interaction")).isSameAs(listener);
        assertThat(session.getInner().config().getEnv("interaction")).isSameAs(listener);
        assertThat(session.getEnvs()).containsEntry("requestToken", "current").containsEntry("retained", true);
        session.getInner().config().setEnvs(Map.of("requestToken", "updated"));
        assertThat(AgentSessions.env(session, "requestToken")).isEqualTo("updated");
    }

    @Test
    void coreCopiesEnvironmentsWhilePreservingResponseCollectorIdentity() {
        var envs = new LinkedHashMap<String, Object>();
        ResponseMetadataAccessor.initialize(envs);
        var parent = AgentSessions.create("collector-" + UUID.randomUUID(), envs, null);
        var inner = new DeepAgentSession(parent.getSessionId(), parent.getEnvs(), null);
        ResponseMetadataAccessor.put(inner, "receipt", Map.of("id", "completed"));
        assertThat(ResponseMetadataAccessor.snapshot(parent))
                .containsEntry("receipt", Map.of("id", "completed"));

        var childEnvs = new LinkedHashMap<>(parent.getEnvs());
        childEnvs.remove(ResponseMetadataAccessor.RESPONSE_METADATA);
        var child = new DeepAgentSession("isolated-child", childEnvs, null);
        ResponseMetadataAccessor.put(child, "child-receipt", true);
        assertThat(ResponseMetadataAccessor.snapshot(child)).isEmpty();
        assertThat(ResponseMetadataAccessor.snapshot(parent)).doesNotContainKey("child-receipt");
    }

    @Test
    void restoresBusinessStateWithoutReusingPreviousRequestEnvironment() {
        String conversation = "checkpoint-" + UUID.randomUUID();
        var card = AgentCard.builder().id("checkpoint-agent").build();
        var first = AgentSessions.create(conversation, Map.of("requestToken", "first"), card);
        first.preRun(Map.of("inputs", Map.of("query", "start")));
        first.updateState(Map.of("moa.test.plan", "waiting-for-confirmation"));
        first.postRun();

        var next = AgentSessions.create(conversation, Map.of("requestToken", "second"), card);
        next.preRun(Map.of("inputs", Map.of("query", "continue")));
        assertThat(next.getState("moa.test.plan")).isEqualTo("waiting-for-confirmation");
        assertThat(next.getEnv("requestToken")).isEqualTo("second");
        assertThat(next.getState("requestToken")).isNull();
        next.postRun();
    }
}
