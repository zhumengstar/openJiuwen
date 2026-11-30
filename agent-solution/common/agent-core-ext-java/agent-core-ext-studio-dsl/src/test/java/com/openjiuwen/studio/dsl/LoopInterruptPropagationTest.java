/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.graph.pregel.GraphInterrupt;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.studio.dsl.adapter.control.StudioLoopGroupAssembler;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.nodes.FlowLoopNode;
import com.openjiuwen.studio.dsl.testsupport.AssemblyTestSupport;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * A QA/questioner interrupt raised inside a loop body must reach the caller workflow.
 *
 * <p>core's Pregel returns {@code GraphInterrupt} as a status map when {@code parent_ns} is
 * absent (top-level) and rethrows it for nested graphs. Python's loop component invokes the body
 * with {@code InnerPregelConfig(parent_ns=component_id)}; the Java adapter must do the same,
 * otherwise the interrupt is swallowed, the loop finishes and the parent workflow keeps running
 * instead of surfacing the question to the user (dryrun case28 turn3).</p>
 *
 * @since 0.1.3
 */
class LoopInterruptPropagationTest {
    @Test
    void loopBodyInterruptReachesCaller() {
        ComponentExecutable<Object, Object> interrupting = new ComponentExecutable<>() {
            @Override
            public Object invoke(Object inputs, NodeSessionApi session, ModelContext context) {
                return sneakyThrow(new GraphInterrupt("请告诉我具体修改内容"));
            }
        };
        FlowLoopNode loop = AssemblyTestSupport.loopNode(
                "node_loop",
                Map.of("loopType", "numLoop", "output_schema", Map.of("text", "result")),
                List.of(new StudioLoopGroupAssembler.OrderedLoopBodyChild(
                        "body",
                        new StudioLoopGroupAssembler.LoopBodyChild(
                                interrupting, Map.of("index", "${node_loop.index}")))),
                NodeBuildContext.defaults("wf"));

        assertThatThrownBy(() -> loop.invoke(
                        Map.of("userFields", Map.of(), "numLoopVar", 3),
                        mock(NodeSessionApi.class),
                        null))
                .as("a nested loop must rethrow GraphInterrupt instead of returning a status map")
                .isInstanceOf(GraphInterrupt.class);
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> Object sneakyThrow(Throwable failure) throws T {
        throw (T) failure;
    }
}
