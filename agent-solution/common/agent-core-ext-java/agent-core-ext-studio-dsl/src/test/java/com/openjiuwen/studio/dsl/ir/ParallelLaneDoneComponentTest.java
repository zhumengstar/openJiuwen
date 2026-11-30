/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.session.NodeSessionApi;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * H2 parity: stream lane-done must implement {@code transform()} and batch {@code invoke} returns
 * empty control marker (Python {@code _ParallelTransformLaneDoneComponent} /
 * {@code _ParallelInvokeLaneDoneComponent}).
 *
 * @since 0.1.3
 */
class ParallelLaneDoneComponentTest {
    @Test
    void invoke_returnsEmptyControlMarker() {
        ParallelLaneDoneComponent done = new ParallelLaneDoneComponent();
        Object out =
                done.invoke(
                        Map.of("lane", "payload"),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        assertThat(out).isInstanceOf(Map.class);
        assertThat((Map<?, ?>) out).isEmpty();
    }

    @Test
    void transform_doesNotThrowUnsupportedOperation() {
        ParallelLaneDoneComponent done = new ParallelLaneDoneComponent();
        NodeSessionApi noSession = null;
        assertThatCode(() -> done.transform(Map.of(), noSession, null))
                .doesNotThrowAnyException();
    }

    @Test
    void transform_forwardsChunksFromNestedStreamIterator() {
        ParallelLaneDoneComponent done = new ParallelLaneDoneComponent();
        List<Object> chunks = List.of(Map.of("delta", "a"), Map.of("delta", "b"));
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("userFields", Map.of("stream", chunks.iterator()));

        NodeSessionApi noSession = null;
        List<Object> forwarded = drain(done.transform(inputs, noSession, null));
        assertThat(forwarded).containsExactlyElementsOf(chunks);
    }

    @Test
    void flattenStreamInputs_recursesMapAndList_yieldsIteratorChunksAsIs() {
        List<Object> chunks = List.of("c1", "c2");
        Map<String, Object> nested = Map.of("stream", chunks.iterator());
        List<Object> flat = ParallelLaneDoneComponent.flattenStreamInputs(Map.of("userFields", nested));
        assertThat(flat).containsExactly("c1", "c2");
    }

    @Test
    void flattenStreamInputs_nullYieldsEmpty() {
        assertThat(ParallelLaneDoneComponent.flattenStreamInputs(null)).isEmpty();
    }

    @Test
    void stream_yieldsSingleEmptyMarker() {
        ParallelLaneDoneComponent done = new ParallelLaneDoneComponent();
        List<Object> frames =
                drain(
                        done.stream(
                                Map.of("x", 1),
                                com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                new com.openjiuwen.studio.dsl.testsupport.StubModelContext()));
        assertThat(frames).hasSize(1);
        assertThat(frames.get(0)).isInstanceOf(Map.class);
        assertThat((Map<?, ?>) frames.get(0)).isEmpty();
    }

    private static List<Object> drain(Iterator<Object> it) {
        List<Object> out = new ArrayList<>();
        while (it.hasNext()) {
            out.add(it.next());
        }
        return out;
    }
}
