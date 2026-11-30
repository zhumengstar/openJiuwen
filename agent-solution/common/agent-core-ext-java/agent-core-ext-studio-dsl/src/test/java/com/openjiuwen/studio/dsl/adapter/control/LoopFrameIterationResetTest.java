/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.adapter.control;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.ComponentExecutable;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Python runs each loop iteration as a fresh body scope: sibling node outputs from the previous
 * iteration must not be visible through {@code ${node_x.userFields.y}}. core keeps the body in a
 * single LoopGroup, so the assembler drops node-scoped frame bags when the iteration advances.
 *
 * @since 0.1.3
 */
class LoopFrameIterationResetTest {
    @Test
    void siblingOutputDoesNotSurviveNextIteration() {
        AtomicReference<Map<String, Object>> frame = new AtomicReference<>();
        AtomicReference<Map<String, Object>> seedRef = new AtomicReference<>(Map.of("query", "q"));
        AtomicReference<Object> iterationRef = new AtomicReference<>();
        frame.set(new LinkedHashMap<>(seedRef.get()));

        FakeChild writer = new FakeChild(index -> index == 0
                ? Map.of("userFields", Map.of("stale", "iteration-0"))
                : Map.of("userFields", Map.of()));
        FakeChild reader = new FakeChild(index -> Map.of("userFields", Map.of()));
        StudioLoopGroupAssembler.StudioLoopBodyAdapter writerAdapter =
                new StudioLoopGroupAssembler.StudioLoopBodyAdapter(
                        writer, null, frame, "loop_1", "node_a", Map.of(), seedRef, iterationRef);
        StudioLoopGroupAssembler.StudioLoopBodyAdapter readerAdapter =
                new StudioLoopGroupAssembler.StudioLoopBodyAdapter(
                        reader, null, frame, "loop_1", "node_b",
                        Map.of("seen", "${node_a.userFields.stale}"), seedRef, iterationRef);

        NodeSessionApi noSession = null;
        writerAdapter.invoke(Map.of("userFields", Map.of("index", 0)), noSession, null);
        readerAdapter.invoke(Map.of("userFields", Map.of("index", 0)), noSession, null);
        assertThat(userFields(reader.lastInputs))
                .as("same iteration sees the sibling output")
                .containsEntry("seen", "iteration-0");

        writerAdapter.invoke(Map.of("userFields", Map.of("index", 1)), noSession, null);
        readerAdapter.invoke(Map.of("userFields", Map.of("index", 1)), noSession, null);
        assertThat(userFields(reader.lastInputs))
                .as("next iteration must not see the previous iteration's sibling output")
                .doesNotContainKey("seen");
        assertThat(frame.get()).as("stale node bag is dropped")
                .doesNotContainKey("node_a");
        assertThat(userFields(reader.lastInputs)).as("loop seed survives the reset")
                .containsEntry("query", "q");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> userFields(Object inputs) {
        assertThat(inputs).isInstanceOf(Map.class);
        Object uf = ((Map<String, Object>) inputs).get("userFields");
        assertThat(uf).isInstanceOf(Map.class);
        return (Map<String, Object>) uf;
    }

    @FunctionalInterface
    private interface OutputByIndex {
        /**
         * Produce the fake child node output for one loop iteration.
         *
         * @param index loop iteration index
         * @return output map of the fake child node
         */
        Map<String, Object> apply(int index);
    }

    private static final class FakeChild extends ComponentExecutable<Object, Object> {
        private final OutputByIndex output;
        private Object lastInputs;

        FakeChild(OutputByIndex output) {
            this.output = output;
        }

        @Override
        public Object invoke(Object inputs, NodeSessionApi session, ModelContext context) {
            lastInputs = inputs;
            int index = 0;
            if (inputs instanceof Map<?, ?> in && in.get("userFields") instanceof Map<?, ?> uf
                    && uf.get("index") instanceof Number number) {
                index = number.intValue();
            }
            return output.apply(index);
        }
    }
}
