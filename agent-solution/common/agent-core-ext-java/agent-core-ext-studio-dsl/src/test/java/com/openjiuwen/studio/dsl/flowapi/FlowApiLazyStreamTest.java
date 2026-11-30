/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Issue #406 M7 — FlowApi stream laziness parity with Python oracle
 * ({@code jiuwen/extension/workflow_node/flow_api.py:327-383, 689-762}).
 *
 * <p>Oracle semantics under test:
 * <ul>
 *   <li>{@code stream} is an async generator that yields each frame as the underlying
 *       {@code astream} item arrives ({@code async for schema in
 *       _transform_async_stream_data(...): yield schema}) — the first frame must be
 *       consumable while the underlying stream is still open.</li>
 *   <li>Frames already produced are delivered before a mid-stream failure surfaces
 *       (eager collection discards them).</li>
 *   <li>errIgnore suppression frame: a failure during iteration yields exactly one
 *       {@code OutputSchema(type="error", index=0, payload={userFields: suppression})}
 *       and the wrapped error then terminates the iteration (oracle {@code yield} + {@code raise}).</li>
 *   <li>The finish frame ({@code messages_type="finish"}) is only emitted after the underlying
 *       iterator is exhausted without failure.</li>
 * </ul>
 *
 * @since 2026-09-29
 */
class FlowApiLazyStreamTest {
    private static final Map<String, Object> OUTPUTS_CONF =
            Map.of("userFields", Map.of("outputs", List.of(Map.of("id", "out", "required", true))));

    /**
     * Underlying iterator that hands out one item, then blocks in {@code hasNext()} until a
     * gate opens — models an SSE server that sent the first data line and keeps the second pending.
     */
    private static final class FirstItemThenPendingIterator implements Iterator<Object> {
        private final CountDownLatch gate;
        private boolean firstTaken;
        private volatile boolean secondPullEntered;

        FirstItemThenPendingIterator(CountDownLatch gate) {
            this.gate = gate;
        }

        boolean secondPullEntered() {
            return secondPullEntered;
        }

        @Override
        public boolean hasNext() {
            if (!firstTaken) {
                return true;
            }
            secondPullEntered = true;
            try {
                gate.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException("interrupted while waiting for pending frame", e);
            }
            return false;
        }

        @Override
        public Object next() {
            if (!firstTaken) {
                firstTaken = true;
                return "{\"out\": \"lazy-first\"}";
            }
            throw new NoSuchElementException();
        }
    }

    /** Underlying iterator: one item, then a failure on the next pull. */
    private static final class OneItemThenFailingIterator<E extends RuntimeException>
            implements Iterator<Object> {
        private final E failure;
        private boolean firstTaken;

        OneItemThenFailingIterator(E failure) {
            this.failure = failure;
        }

        @Override
        public boolean hasNext() {
            return true;
        }

        @Override
        public Object next() {
            if (!firstTaken) {
                firstTaken = true;
                return "{\"out\": \"a\"}";
            }
            throw failure;
        }
    }

    /** Underlying iterator: fails on the very first pull — no streaming frame is ever produced. */
    private static final class FailingIterator<E extends RuntimeException> implements Iterator<Object> {
        private final E failure;

        FailingIterator(E failure) {
            this.failure = failure;
        }

        @Override
        public boolean hasNext() {
            return true;
        }

        @Override
        public Object next() {
            throw failure;
        }
    }

    private static FlowApiEngine engineWithAstream(Iterator<Object> underlying, Map<String, Object> conf) {
        Map<String, Object> configs = new java.util.LinkedHashMap<>(conf);
        configs.putAll(OUTPUTS_CONF);
        FlowApiEngine engine = new FlowApiEngine("node_plugin", new FlowApiEngine.TestBridge() {
            @Override
            public Map<String, Object> ainvoke(String apiId, Map<String, Object> inputs,
                    Map<String, String> headers) {
                return Map.of();
            }

            @Override
            public Iterator<Object> astream(String apiId, Map<String, Object> inputs,
                    Map<String, String> headers) {
                return underlying;
            }
        });
        engine.init(configs);
        return engine;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> userFieldsOf(Object frame) {
        return (Map<String, Object>) ((Map<String, Object>) frame).get(FlowApiEngine.USER_FIELDS);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> streamMetaOf(Object frame) {
        return (Map<String, Object>) ((Map<String, Object>) frame).get("__stream_metadata__");
    }

    @Test
    void stream_firstFrameArrivesBeforeUnderlyingIsDrained() throws Exception {
        // Oracle: async-for yields per item — the consumer gets frame #1 while item #2 is still
        // in flight. Eager collection would block inside stream() until the gate opens.
        CountDownLatch gate = new CountDownLatch(1);
        FirstItemThenPendingIterator underlying = new FirstItemThenPendingIterator(gate);
        FlowApiEngine engine = engineWithAstream(underlying, Map.of());
        AtomicReference<Iterator<Object>> holder = new AtomicReference<>();
        ExecutorService pool =
                new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        try {
            Future<Object> firstFrame = pool.submit(() -> {
                Iterator<Object> it = engine.stream(
                        Map.of("userFields", Map.of()),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
                holder.set(it);
                return it.next();
            });
            Object frame = firstFrame.get(2, TimeUnit.SECONDS);
            // Laziness: the 2nd underlying pull has not been entered, let alone resolved.
            assertThat(underlying.secondPullEntered()).isFalse();
            assertThat(gate.getCount()).isEqualTo(1);
            assertThat(userFieldsOf(frame)).containsEntry("out", "lazy-first");
            assertThat(streamMetaOf(frame)).containsEntry("messages_type", "streaming");
            // Release the pending 2nd frame: pipeline still completes with the finish frame.
            gate.countDown();
            Iterator<Object> it = holder.get();
            List<Object> rest = new ArrayList<>();
            it.forEachRemaining(rest::add);
            assertThat(rest).hasSize(1);
            assertThat(streamMetaOf(rest.get(0))).containsEntry("messages_type", "finish");
            // finish frame carries the raw accumulated item text (oracle str(item) semantics).
            assertThat(userFieldsOf(rest.get(0))).containsEntry("out", "{\"out\": \"lazy-first\"}");
        } finally {
            gate.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void stream_normalPipeline_keepsStreamingAndFinishFrames() {
        FlowApiEngine engine = engineWithAstream(
                Arrays.<Object>asList("{\"out\": \"a\"}", "{\"out\": \"b\"}").iterator(), Map.of());
        Iterator<Object> it = engine.stream(
                Map.of("userFields", Map.of()),
                com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        List<Object> frames = new ArrayList<>();
        it.forEachRemaining(frames::add);
        assertThat(frames).hasSize(3);
        assertThat(userFieldsOf(frames.get(0))).containsEntry("out", "a");
        assertThat(streamMetaOf(frames.get(0))).containsEntry("messages_type", "streaming");
        assertThat(userFieldsOf(frames.get(1))).containsEntry("out", "b");
        assertThat(streamMetaOf(frames.get(2))).containsEntry("messages_type", "finish");
        // Oracle final_output accumulates str(item) — the RAW item text, not the parsed answer
        // (flow_api.py:667/673: final_output_dict["final_output"] += str(item.content)/str(item)).
        assertThat(userFieldsOf(frames.get(2))).containsEntry("out", "{\"out\": \"a\"}{\"out\": \"b\"}");
    }

    /**
     * Python {@code get_stream_output}: after a clean STREAM finish, cached userFields are
     * available for Vertex io_state writeback (non-stream downstream ${refs}).
     */
    @Test
    void stream_finish_cachesGetStreamOutputForWriteback() {
        FlowApiEngine engine = engineWithAstream(
                Arrays.<Object>asList("{\"out\": \"a\"}", "{\"out\": \"b\"}").iterator(), Map.of());
        assertThat(engine.getStreamOutput()).isEmpty();
        Iterator<Object> it = engine.stream(Map.of("userFields", Map.of()), null, null);
        List<Object> drained = new ArrayList<>();
        it.forEachRemaining(drained::add);
        assertThat(drained).isNotEmpty();
        Map<String, Object> writeback = engine.getStreamOutput();
        assertThat(writeback).isNotEmpty();
        assertThat(userFieldsOf(writeback)).containsEntry("out", "{\"out\": \"a\"}{\"out\": \"b\"}");
    }

    @Test
    void stream_midStreamErrIgnore_suppressionFrameThenWrappedError() {
        // Oracle flow_api.py:413-433 — except arm yields OutputSchema(type="error") first,
        // then raises. Frames produced before the failure are NOT discarded.
        RuntimeException failure = new IllegalStateException("SSE read deadline exceeded");
        FlowApiEngine engine = engineWithAstream(new OneItemThenFailingIterator<>(failure), Map.of(
                "exceptionEnable", true,
                "exceptionSuppression", "{\"fallback\": \"default_value\"}"));
        Iterator<Object> it = engine.stream(
                Map.of("userFields", Map.of()),
                com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        Object first = it.next();
        assertThat(userFieldsOf(first)).containsEntry("out", "a");
        Object suppression = it.next();
        assertThat(suppression).isInstanceOf(OutputSchema.class);
        OutputSchema schema = suppression instanceof OutputSchema os ? os : null;
        assertThat(schema.getType()).isEqualTo("error");
        assertThat(schema.getIndex()).isZero();
        assertThat(schema.getPayload())
                .isEqualTo(Map.of(FlowApiEngine.USER_FIELDS, Map.of("fallback", "default_value")));
        // No finish frame: the wrapped failure terminates the iteration (oracle raise-after-yield).
        assertThatThrownBy(() -> it.hasNext())
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("101745");
    }

    @Test
    void stream_firstItemErrIgnore_suppressionFrameIsOnlyFrame() {
        RuntimeException failure = new IllegalStateException("SSE read deadline exceeded");
        FlowApiEngine engine = engineWithAstream(new FailingIterator<>(failure), Map.of(
                "exceptionEnable", true,
                "exceptionSuppression", "{\"fallback\": \"default_value\"}"));
        Iterator<Object> it = engine.stream(
                Map.of("userFields", Map.of()),
                com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        assertThat(it.hasNext()).isTrue();
        assertThat(it.next()).isInstanceOf(OutputSchema.class);
        assertThatThrownBy(() -> it.hasNext())
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("101745");
    }

    @Test
    void stream_midStreamNodeExecutionError_noErrIgnoreKeepsErrorCode() {
        // Oracle: CommonJiuWenBaseException / JiuWenBaseException arms re-raise the original
        // error code (no 101745 rewrite, no suppression frame without errIgnore).
        NodeExecutionException failure =
                FlowApiErrors.ofCode("node_plugin", 105001, "plugin flow execute inner failed");
        FlowApiEngine engine = engineWithAstream(new OneItemThenFailingIterator<>(failure), Map.of());
        Iterator<Object> it = engine.stream(
                Map.of("userFields", Map.of()),
                com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        assertThat(userFieldsOf(it.next())).containsEntry("out", "a");
        assertThatThrownBy(() -> it.next())
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("105001");
    }

    @Test
    void stream_midStreamFailureWithoutErrIgnore_wrapsAsExecuteError() {
        RuntimeException failure = new IllegalStateException("SSE read deadline exceeded");
        FlowApiEngine engine = engineWithAstream(new OneItemThenFailingIterator<>(failure), Map.of());
        Iterator<Object> it = engine.stream(
                Map.of("userFields", Map.of()),
                com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        assertThat(userFieldsOf(it.next())).containsEntry("out", "a");
        assertThatThrownBy(() -> it.hasNext())
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("101745");
    }

    @Test
    void stream_preStreamFailureWithoutErrIgnore_throwsAtCallTime() {
        // Java runs setup + backend connect eagerly inside stream() (the consumer has no
        // iterator yet); Python async generators defer the same work to the first __anext__.
        // Pre-existing structural difference, kept on purpose.
        FlowApiEngine failing = engineWithFailingAstream(Map.of());
        assertThatThrownBy(
                () -> failing.stream(
                        Map.of("userFields", Map.of()),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("101745");
    }

    @Test
    void stream_preStreamFailureWithErrIgnore_stillThrowsAtCallTime() {
        // Same eager-setup boundary as above: errIgnore cannot inject a suppression frame the
        // consumer has no iterator to receive through. Mid-iteration failures (see tests above)
        // are where the suppression frame parity lives.
        FlowApiEngine failing = engineWithFailingAstream(Map.of(
                "exceptionEnable", true,
                "exceptionSuppression", "{\"fallback\": \"default_value\"}"));
        assertThatThrownBy(
                () -> failing.stream(
                        Map.of("userFields", Map.of()),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("101745");
    }

    private static FlowApiEngine engineWithFailingAstream(Map<String, Object> extra) {
        Map<String, Object> configs = new java.util.LinkedHashMap<>(OUTPUTS_CONF);
        configs.putAll(extra);
        FlowApiEngine engine = new FlowApiEngine("node_plugin", new FlowApiEngine.TestBridge() {
            @Override
            public Map<String, Object> ainvoke(String apiId, Map<String, Object> inputs,
                    Map<String, String> headers) {
                return Map.of();
            }

            @Override
            public Iterator<Object> astream(String apiId, Map<String, Object> inputs,
                    Map<String, String> headers) {
                throw new IllegalStateException("connect refused");
            }
        });
        engine.init(configs);
        return engine;
    }
}
