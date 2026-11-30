/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.verification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.junit.jupiter.api.Test;

import java.util.AbstractMap;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Tests verifier matching, one-shot behavior and per-run isolation. */
class CompletionGateRailTest {
    @Test
    void firesOnceOnlyForConfiguredVerifierAndBooleanSuccess() {
        CompletionGateRail rail = new CompletionGateRail("verify_report", "accepted", "out/report.json");

        rail.afterToolCall(toolContext("other", Map.of("accepted", true)));
        rail.afterToolCall(toolContext("verify_report", Map.of("accepted", false)));
        rail.afterToolCall(toolContext("verify_report", Map.of("accepted", true)));
        rail.afterToolCall(toolContext("verify_report", Map.of("accepted", true)));

        assertThat(rail.fired()).isTrue();
        assertThat(rail.injections()).isEqualTo(1);
    }

    @Test
    void resetsStateForEachHostInvocation() {
        CompletionGateRail rail = new CompletionGateRail("verify", "valid", "out/result.json");
        rail.afterToolCall(toolContext("verify", Map.of("valid", true)));

        rail.beforeInvoke(AgentCallbackContext.builder().agent(new Object())
                .extra(new HashMap<>()).build());

        assertThat(rail.fired()).isFalse();
        assertThat(rail.injections()).isZero();
    }

    @Test
    void concurrentSuccessfulCallbacksInjectOnlyOnce() throws Exception {
        CompletionGateRail rail = new CompletionGateRail("verify", "valid", "out/result.json");
        Map<String, Object> result = new RendezvousMap();

        ThreadPoolExecutor executor = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(2));
        try {
            var first = executor.submit(() -> rail.afterToolCall(toolContext("verify", result)));
            var second = executor.submit(() -> rail.afterToolCall(toolContext("verify", result)));
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }

        assertThat(rail.fired()).isTrue();
        assertThat(rail.injections()).isEqualTo(1);
    }

    @Test
    void rejectsBlankConfiguration() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new CompletionGateRail(" ", "valid", "out/result.json"))
                .withMessageContaining("verifierToolName");
    }

    private static AgentCallbackContext toolContext(String toolName, Object result) {
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolName(toolName);
        inputs.setToolArgs(Map.of());
        inputs.setToolResult(result);
        return AgentCallbackContext.builder().agent(new Object()).inputs(inputs)
                .extra(new HashMap<>()).build();
    }

    private static final class RendezvousMap extends AbstractMap<String, Object> {
        private final CyclicBarrier barrier = new CyclicBarrier(2);

        @Override
        public Object get(Object key) {
            try {
                barrier.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new IllegalStateException("concurrent callback interrupted", e);
            } catch (BrokenBarrierException | TimeoutException e) {
                throw new IllegalStateException("concurrent callbacks did not rendezvous", e);
            }
            return Boolean.TRUE;
        }

        @Override
        public Set<Entry<String, Object>> entrySet() {
            return Collections.emptySet();
        }
    }
}