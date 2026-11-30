/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.adapter.control;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.graph.Vertex;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.core.workflow.component.ComponentAbility;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Streaming loop body: the adapter must delegate to the child {@code stream()} and fold the
 * finished stream output into the cross-iteration frame (mirrors the invoke path).
 *
 * @since 0.1.3
 */
class StreamingLoopBodyAdapterTest {
    @Test
    void streamDelegatesAndCapturesFrame() {
        FakeChild child = new FakeChild(List.of("chunk-1", "chunk-2"), Map.of("userFields", Map.of("answer", "done")));
        AtomicReference<Map<String, Object>> frame = new AtomicReference<>(new LinkedHashMap<>());
        StudioLoopGroupAssembler.StudioLoopBodyAdapter adapter =
                new StudioLoopGroupAssembler.StudioLoopBodyAdapter(
                        child, null, frame, "loop_1", "body_1", Map.of());

        NodeSessionApi noSession = null;
        List<Object> chunks = new ArrayList<>();
        Iterator<Object> streamed =
                adapter.stream(Map.of("userFields", Map.of("index", 1)), noSession, null);
        streamed.forEachRemaining(chunks::add);

        assertThat(chunks).containsExactly("chunk-1", "chunk-2");
        assertThat(child.streamCalls).isEqualTo(1);
        assertThat(child.lastInputs).as("body inputs keep index and expose loop-scoped bag")
                .isInstanceOfSatisfying(Map.class, inputs -> {
                    Object userFields = ((Map<?, ?>) inputs).get("userFields");
                    assertThat(userFields).isInstanceOfSatisfying(Map.class, uf -> {
                        assertThat(((Map<?, ?>) uf).get("index")).isEqualTo(1);
                        assertThat(((Map<?, ?>) uf).get("loop_1"))
                                .isEqualTo(Map.of("index", 1));
                    });
                });
        assertThat(frame.get()).containsEntry("answer", "done");
    }

    @Test
    void loopBodyChildCarriesAbilities() {
        StudioLoopGroupAssembler.LoopBodyChild child =
                new StudioLoopGroupAssembler.LoopBodyChild(
                        new FakeChild(List.of(), Map.of()), Map.of(), List.of(ComponentAbility.STREAM));
        assertThat(child.abilities()).containsExactly(ComponentAbility.STREAM);
    }

    private static final class FakeChild extends ComponentExecutable<Object, Object>
            implements Vertex.StreamOutputProvider {
        private final List<Object> frames;
        private final Map<String, Object> finalOutput;
        private int streamCalls;
        private Object lastInputs;

        FakeChild(List<Object> frames, Map<String, Object> finalOutput) {
            this.frames = frames;
            this.finalOutput = finalOutput;
        }

        @Override
        public Object invoke(Object inputs, NodeSessionApi session, ModelContext context) {
            return Map.of();
        }

        @Override
        public Iterator<Object> stream(Object inputs, NodeSessionApi session, ModelContext context) {
            streamCalls++;
            lastInputs = inputs;
            return frames.iterator();
        }

        @Override
        public Map<String, Object> getStreamOutput() {
            return finalOutput;
        }
    }
}
