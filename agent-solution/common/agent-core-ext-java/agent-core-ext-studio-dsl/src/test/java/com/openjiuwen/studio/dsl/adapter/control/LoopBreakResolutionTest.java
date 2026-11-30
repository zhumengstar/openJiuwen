/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.adapter.control;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.nodes.FlowLoopNode;
import com.openjiuwen.studio.dsl.testsupport.AssemblyTestSupport;
import com.openjiuwen.studio.dsl.util.ConditionEvaluator;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Loop break semantics used by the confirmation workflow (dryrun case2).
 *
 * <p>Python evaluates the loop break expression against the loop session state, and the break
 * component runs at the end of every iteration path. The Java adapter must therefore (a) expose
 * live {@code MEMORY_VARIABLE} / {@code node_start.memory} values to the expression and (b) wire
 * the break component after every derived iteration-end node, not only the last declared body id.
 * </p>
 *
 * @since 0.1.3
 */
class LoopBreakResolutionTest {
    @Test
    void breakExpressionSeesLiveSessionMemory() {
        NodeSessionApi session = mock(NodeSessionApi.class);
        Map<String, Object> memory = new LinkedHashMap<>();
        memory.put("classification_id", 1);
        when(session.getGlobalState("MEMORY_VARIABLE")).thenReturn(memory);

        Map<String, Object> env = StudioLoopGroupAssembler.StudioLoopBreakAdapter.breakEnv(
                new AtomicReference<>(Map.of()), Map.of(), session);

        assertThat(ConditionEvaluator.matches(
                "(${node_start.memory.classification_id} != 0)", env))
                .as("break condition sees the value written by a body setVariable")
                .isTrue();
    }

    @Test
    void breakRunsAtEveryDerivedIterationEnd() {
        AtomicInteger rounds = new AtomicInteger();
        ComponentExecutable<Object, Object> endLane = new ComponentExecutable<>() {
            @Override
            public Object invoke(Object inputs, NodeSessionApi session, ModelContext context) {
                rounds.incrementAndGet();
                return Map.of("userFields", Map.of());
            }
        };
        ComponentExecutable<Object, Object> otherLane = new ComponentExecutable<>() {
            @Override
            public Object invoke(Object inputs, NodeSessionApi session, ModelContext context) {
                return Map.of("userFields", Map.of());
            }
        };

        Map<String, Object> config = new LinkedHashMap<>();
        config.put("loopType", "numLoop");
        config.put("loop_number", 5);
        config.put("endNodes", List.of("end_lane"));
        config.put("connections", List.of(Map.of("from", "other_lane", "to", "end_lane")));
        config.put("breakCondition", "true");
        FlowLoopNode loop = AssemblyTestSupport.loopNode(
                "node_loop",
                config,
                List.of(
                        new StudioLoopGroupAssembler.OrderedLoopBodyChild(
                                "end_lane",
                                new StudioLoopGroupAssembler.LoopBodyChild(endLane, Map.of())),
                        new StudioLoopGroupAssembler.OrderedLoopBodyChild(
                                "other_lane",
                                new StudioLoopGroupAssembler.LoopBodyChild(otherLane, Map.of()))),
                NodeBuildContext.defaults("wf"));

        loop.invoke(Map.of("userFields", Map.of(), "numLoopVar", 5),
                mock(NodeSessionApi.class), null);

        assertThat(rounds.get())
                .as("break condition is evaluated on the derived iteration-end lane")
                .isEqualTo(1);
    }
}
