/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.WorkflowComponent;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Parallel lane-done barrier.
 *
 * <p>Batch lanes use invoke (Python {@code _ParallelInvokeLaneDoneComponent} → {@code {}}). Stream
 * lanes register {@code TRANSFORM} and use {@link #transform} (Python {@code
 * _ParallelTransformLaneDoneComponent}) to forward upstream stream chunks.
 *
 * @since 0.1.1
 */
public final class ParallelLaneDoneComponent extends WorkflowComponent {
    /**
     * Control marker when a parallel batch lane completes.
     *
     * @param inputs unused lane inputs
     * @param session node session
     * @param context model context
     * @return empty map (oracle control marker)
     */
    @Override
    public Object invoke(Object inputs, NodeSessionApi session, ModelContext context) {
        return Map.of();
    }

    /**
     * Forward stream chunks for a stream-preserving parallel lane-done.
     *
     * @param inputs stream inputs schema map / nested iterators (Python {@code
     *     _iter_parallel_stream_inputs})
     * @param session node session
     * @param context model context
     * @return iterator of forwarded chunks
     */
    @Override
    public Iterator<Object> transform(Object inputs, NodeSessionApi session, ModelContext context) {
        return flattenStreamInputs(inputs).iterator();
    }

    /**
     * Batch-style stream fallback: one empty control marker frame.
     *
     * @param inputs unused
     * @param session node session
     * @param context model context
     * @return single empty-map frame
     */
    @Override
    public Iterator<Object> stream(Object inputs, NodeSessionApi session, ModelContext context) {
        return List.of(invoke(inputs, session, context)).iterator();
    }

    /**
     * Flatten nested stream inputs into chunk list (Python {@code _iter_parallel_stream_inputs}).
     *
     * @param inputs raw transform inputs
     * @return ordered chunks
     */
    static List<Object> flattenStreamInputs(Object inputs) {
        List<Object> out = new ArrayList<>();
        collectStreamInputs(inputs, out);
        return out;
    }

    private static void collectStreamInputs(Object inputs, List<Object> out) {
        if (inputs == null) {
            return;
        }
        // Iterator yields chunks as-is (Python async-iter path).
        if (inputs instanceof Iterator<?> it) {
            while (it.hasNext()) {
                out.add(it.next());
            }
            return;
        }
        if (inputs instanceof Map<?, ?> m) {
            for (Object value : m.values()) {
                collectStreamInputs(value, out);
            }
            return;
        }
        if (inputs instanceof Iterable<?> iterable) {
            for (Object value : iterable) {
                collectStreamInputs(value, out);
            }
            return;
        }
        out.add(inputs);
    }
}
