/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.adapter;

import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.internal.NodeSession;
import com.openjiuwen.core.session.state.WorkflowCommitState;

import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Studio-only parity with Python {@code get_stream_output} writeback — without changing core
 * {@code Vertex}. After STREAM frames are consumed, cached finish payload is written into the
 * current node's io_state so non-stream downstream {@code ${node.userFields…}} can resolve.
 *
 * @since 0.1.2
 */
public final class StreamOutputWriteBack {
    private StreamOutputWriteBack() {
    }

    /**
     * Wrap a stream iterator and write {@code outputSupplier} into session once it becomes
     * non-null (typically after the finish frame is produced).
     *
     * @param session node session (may be {@code null} in unit tests)
     * @param inner underlying stream frames
     * @param outputSupplier finish payload {@code {userFields:…}}, or empty/null if not ready
     * @return wrapping iterator
     */
    public static Iterator<Object> wrapping(
            NodeSessionApi session, Iterator<Object> inner, Supplier<Map<String, Object>> outputSupplier) {
        Objects.requireNonNull(inner, "inner");
        Objects.requireNonNull(outputSupplier, "outputSupplier");
        return new WriteBackIterator(session, inner, outputSupplier);
    }

    /**
     * Write {@code output} as the current node outputs when session state supports it.
     *
     * @param session node session
     * @param output finish payload (same shape as invoke results)
     */
    public static void apply(NodeSessionApi session, Map<String, Object> output) {
        if (session == null || output == null || output.isEmpty()) {
            return;
        }
        try {
            if (!(session.getInner() instanceof NodeSession)) {
                return;
            }
            NodeSession nodeSession = (NodeSession) session.getInner();
            if (!(nodeSession.state() instanceof WorkflowCommitState)) {
                return;
            }
            WorkflowCommitState state = (WorkflowCommitState) nodeSession.state();
            state.setOutputs(output);
        } catch (IllegalStateException | ClassCastException | NullPointerException ignored) {
            // soft — same posture as memory write-back helpers
        }
    }

    private static final class WriteBackIterator implements Iterator<Object> {
        private final NodeSessionApi session;
        private final Iterator<Object> inner;
        private final Supplier<Map<String, Object>> outputSupplier;
        private boolean wroteBack;

        WriteBackIterator(
                NodeSessionApi session, Iterator<Object> inner, Supplier<Map<String, Object>> outputSupplier) {
            this.session = session;
            this.inner = inner;
            this.outputSupplier = outputSupplier;
        }

        @Override
        public boolean hasNext() {
            boolean more = inner.hasNext();
            if (!more) {
                writeBackIfReady();
            }
            return more;
        }

        @Override
        public Object next() {
            Object frame = inner.next();
            writeBackIfReady();
            return frame;
        }

        private void writeBackIfReady() {
            if (wroteBack) {
                return;
            }
            Map<String, Object> out = outputSupplier.get();
            if (out == null || out.isEmpty()) {
                return;
            }
            apply(session, out);
            wroteBack = true;
        }
    }
}
