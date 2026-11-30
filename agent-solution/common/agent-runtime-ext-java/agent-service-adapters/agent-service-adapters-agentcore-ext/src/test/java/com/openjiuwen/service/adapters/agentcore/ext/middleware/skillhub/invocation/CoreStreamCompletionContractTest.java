/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Records the Core 0.1.17 completion limitation. Stream exhaustion after cancellation is
 * not an actual-producer completion signal and must not be used to accept AC-17.
 */
class CoreStreamCompletionContractTest {
    @Test
    void closeAndExhaustionCanPrecedeActualProducerCompletion() throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        String id = UUID.randomUUID().toString();
        var agent = new ReActAgent(AgentCard.builder().id(id).name(id).build()) {
            @Override
            public Object invoke(Object inputs, AgentSessionApi session, Map<String, Object> kwargs) {
                entered.countDown();
                try {
                    // Models a tool whose underlying resource operation ignores interruption.
                    while (release.getCount() != 0) {
                        try {
                            release.await();
                        } catch (InterruptedException cancellation) {
                            interrupted.countDown();
                        }
                    }
                    return Map.of("output", "finished", "result_type", "answer");
                } finally {
                    finished.countDown();
                }
            }
        };
        var session = new AgentSession(id, Map.of(), agent.getCard());
        var stream = Runner.runAgentStreaming(agent, Map.of("query", "run"), session, null, List.of(StreamMode.OUTPUT));
        try {
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(stream).isInstanceOf(AutoCloseable.class);
            if (stream instanceof AutoCloseable closeable) {
                closeable.close();
            }
            assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(stream.hasNext()).isFalse();
            assertThat(finished.getCount()).as("actual producer is still using its resources").isEqualTo(1);
        } finally {
            release.countDown();
            assertThat(finished.await(5, TimeUnit.SECONDS)).isTrue();
        }
    }
}
