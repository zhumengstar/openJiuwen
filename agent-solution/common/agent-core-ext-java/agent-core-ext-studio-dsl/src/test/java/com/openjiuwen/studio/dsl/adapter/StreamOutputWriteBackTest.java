/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.adapter;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.internal.NodeSession;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.session.state.WorkflowCommitState;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Studio-only stream finish writeback (Python {@code get_stream_output} without core Vertex).
 *
 * @since 0.1.2
 */
class StreamOutputWriteBackTest {
    /**
     * Wrapping iterator invokes the output supplier once frames are pulled (finish cached).
     */
    @Test
    void wrapping_pullsSupplierAfterFrames() {
        WorkflowCommitState root = InMemoryState.create(
                new HashMap<>(),
                new HashMap<>(),
                new HashMap<>(),
                new HashMap<>(),
                new HashMap<>());
        WorkflowSession wf = new WorkflowSession("wf", null, null, root, null);
        NodeSessionApi session = new NodeSessionApi(new NodeSession(wf, "plugin_1"), false);
        AtomicInteger supplierCalls = new AtomicInteger();
        Map<String, Object> payload = Map.of("userFields", Map.of("hit", "ok"));
        Iterator<Object> wrapped =
                StreamOutputWriteBack.wrapping(
                        session,
                        List.<Object>of("chunk-a", "finish").iterator(),
                        () -> {
                            supplierCalls.incrementAndGet();
                            return payload;
                        });
        List<Object> drained = new ArrayList<>();
        while (wrapped.hasNext()) {
            drained.add(wrapped.next());
        }
        assertThat(drained).containsExactly("chunk-a", "finish");
        assertThat(supplierCalls.get()).isGreaterThanOrEqualTo(1);
        // Same write path Vertex uses; dump should retain the payload under the node.
        assertThat(root.dump().toString()).contains("hit");
    }
}
