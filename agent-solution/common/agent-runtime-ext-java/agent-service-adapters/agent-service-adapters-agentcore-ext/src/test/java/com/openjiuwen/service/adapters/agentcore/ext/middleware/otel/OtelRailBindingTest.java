/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import io.opentelemetry.api.trace.Span;

import org.junit.jupiter.api.Test;

import java.util.Iterator;
import java.util.List;
import java.util.UUID;

/**
 * OtelRailBinding 按请求绑定的单元测试。
 */
class OtelRailBindingTest {
    @Test
    void agentInstanceUuidIsStablePerObjectAndDistinctAcrossObjects() {
        BaseAgent firstAgent = new EqualityAgent("same-agent");
        BaseAgent secondAgent = new EqualityAgent("same-agent");

        String firstUuid = OtelRailBinding.agentInstanceUuidOf(firstAgent).orElseThrow();
        String repeatedUuid = OtelRailBinding.agentInstanceUuidOf(firstAgent).orElseThrow();
        String secondUuid = OtelRailBinding.agentInstanceUuidOf(secondAgent).orElseThrow();

        assertThat(UUID.fromString(firstUuid)).isNotNull();
        assertThat(repeatedUuid).isEqualTo(firstUuid);
        assertThat(secondUuid).isNotEqualTo(firstUuid);
        assertThat(OtelRailBinding.agentInstanceUuidOf(null)).isEmpty();
    }

    @Test
    void agentInstanceUuidUsesReferenceIdentityAndSurvivesHashMutation() {
        EqualityAgent firstAgent = new EqualityAgent("same-agent");
        EqualityAgent secondAgent = new EqualityAgent("same-agent");

        String firstUuid = OtelRailBinding.agentInstanceUuidOf(firstAgent).orElseThrow();
        String secondUuid = OtelRailBinding.agentInstanceUuidOf(secondAgent).orElseThrow();
        firstAgent.changeHashCode();

        assertThat(firstAgent).isEqualTo(secondAgent);
        assertThat(secondUuid).isNotEqualTo(firstUuid);
        assertThat(OtelRailBinding.agentInstanceUuidOf(firstAgent)).hasValue(firstUuid);
    }

    @Test
    void bind_nullConversationId_returnsDisabledNoop() {
        OtelRailBinding binding = OtelRailBinding.bind(new Object(), null, null);
        assertThat(binding.isEnabled()).isFalse();
        assertThatCode(binding::close).doesNotThrowAnyException();
    }

    @Test
    void bind_blankConversationId_returnsDisabledNoop() {
        OtelRailBinding binding = OtelRailBinding.bind(new Object(), "  ", null);
        assertThat(binding.isEnabled()).isFalse();
    }

    @Test
    void bind_nullAgent_returnsDisabledNoop() {
        OtelRailBinding binding = OtelRailBinding.bind(null, "conv-1", null);
        assertThat(binding.isEnabled()).isFalse();
        assertThatCode(binding::close).doesNotThrowAnyException();
    }

    private static final class EqualityAgent extends BaseAgent {
        private int hashSalt;

        private EqualityAgent(String id) {
            super(AgentCard.builder().id(id).build());
        }

        private void changeHashCode() {
            hashSalt++;
        }

        @Override
        public BaseAgent configure(Object config) {
            return this;
        }

        @Override
        public Object getConfig() {
            return null;
        }

        @Override
        public Object invoke(Object input, AgentSessionApi session) {
            return null;
        }

        @Override
        public Iterator<Object> stream(Object input, AgentSessionApi session, List<StreamMode> modes) {
            return java.util.Collections.emptyIterator();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof EqualityAgent agent
                    && getCard().getId().equals(agent.getCard().getId());
        }

        @Override
        public int hashCode() {
            return getCard().getId().hashCode() + hashSalt;
        }
    }

    @Test
    void close_isIdempotent() {
        OtelRailBinding binding = OtelRailBinding.bind(null, "conv-1", Span.getInvalid());
        binding.close();
        assertThatCode(binding::close).doesNotThrowAnyException();
    }
}
