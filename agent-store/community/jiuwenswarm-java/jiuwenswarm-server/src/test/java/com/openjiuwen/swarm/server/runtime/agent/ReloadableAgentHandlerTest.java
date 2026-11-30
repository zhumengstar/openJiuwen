/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent;

import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class ReloadableAgentHandlerTest {

    /** Handler that tags every query response with its own instance marker. */
    private static final class TaggedHandler implements AgentHandler {
        private final String tag;
        final AtomicInteger queries = new AtomicInteger();
        final AtomicInteger starts = new AtomicInteger();
        final AtomicInteger stops = new AtomicInteger();
        final CountDownLatch queryEntered = new CountDownLatch(1);
        volatile CountDownLatch releaseQuery;

        TaggedHandler(String tag) {
            this.tag = tag;
        }

        @Override
        public void start() {
            starts.incrementAndGet();
        }

        @Override
        public Optional<Object> prepareTask(ServeRequest request) {
            return Optional.of(tag);
        }

        @Override
        public void completeTask(Optional<Object> taskToken) {
        }

        @Override
        public QueryResponse query(ServeRequest request) {
            queries.incrementAndGet();
            queryEntered.countDown();
            CountDownLatch release = releaseQuery;
            if (release != null) {
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return new QueryResponse(Map.of("tag", tag), request.getConversationId());
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            observer.onComplete();
        }

        @Override
        public void stop() {
            stops.incrementAndGet();
        }
    }

    private static ServeRequest request(String id) {
        ServeRequest request = new ServeRequest();
        request.setConversationId("conv-" + id);
        request.setUserId("alice");
        request.setTenantId("tenant");
        Map<String, Object> message = new java.util.LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", "hello");
        request.setMessages(List.of(message));
        return request;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asTagMap(QueryResponse response) {
        return (Map<String, Object>) response.getResult();
    }

    @Test
    void rebuildSwapsDelegateForNewRequestsAndInvokesSwapCallback() {
        TaggedHandler first = new TaggedHandler("v1");
        TaggedHandler second = new TaggedHandler("v2");
        List<AgentHandler> built = new CopyOnWriteArrayList<>();
        Supplier<AgentHandler> factory = () -> {
            AgentHandler h = built.size() == 0 ? first : second;
            built.add(h);
            return h;
        };
        List<AgentHandler> swapped = new CopyOnWriteArrayList<>();

        ReloadableAgentHandler handler = ReloadableAgentHandler.wrap(factory, swapped::add);
        handler.start();

        assertThat(handler.currentGeneration()).isEqualTo(1);
        assertThat(asTagMap(handler.query(request("r1")))).containsEntry("tag", "v1");
        assertThat(first.queries).hasValue(1);
        assertThat(swapped).isEmpty();

        int newGen = handler.rebuild();

        assertThat(newGen).isEqualTo(2);
        assertThat(handler.currentGeneration()).isEqualTo(2);
        assertThat(handler.activeDelegate()).isSameAs(second);
        assertThat(swapped).containsExactly(second);
        assertThat(asTagMap(handler.query(request("r2")))).containsEntry("tag", "v2");
        assertThat(second.queries).hasValue(1);
        assertThat(first.queries).hasValue(1);

        handler.stop();
        // The retired generation is stopped asynchronously after drain.
        await().atMost(10, TimeUnit.SECONDS).until(() -> first.stops.get() == 1);
        assertThat(second.stops).hasValue(1);
        assertThat(second.starts).hasValue(1);
    }

    @Test
    void inFlightRequestKeepsOldDelegateUntilItCompletes() throws Exception {
        TaggedHandler first = new TaggedHandler("v1");
        TaggedHandler second = new TaggedHandler("v2");
        List<TaggedHandler> built = new CopyOnWriteArrayList<>();
        Supplier<AgentHandler> factory = () -> {
            TaggedHandler h = built.size() == 0 ? first : second;
            built.add(h);
            return h;
        };

        ReloadableAgentHandler handler = ReloadableAgentHandler.wrap(factory);
        handler.start();

        first.releaseQuery = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "test-query");
            t.setDaemon(true);
            return t;
        });
        try {
            Future<QueryResponse> inFlight = pool.submit(() -> handler.query(request("r1")));
            assertThat(first.queryEntered.await(10, TimeUnit.SECONDS)).isTrue();

            handler.rebuild();
            // Old delegate must not be stopped while the request is in flight.
            assertThat(first.stops).hasValue(0);
            // New requests already see the new generation.
            assertThat(asTagMap(handler.query(request("r2")))).containsEntry("tag", "v2");

            first.releaseQuery.countDown();
            assertThat(asTagMap(inFlight.get(10, TimeUnit.SECONDS))).containsEntry("tag", "v1");

            await().atMost(15, TimeUnit.SECONDS).until(() -> first.stops.get() == 1);
        } finally {
            pool.shutdownNow();
            handler.stop();
        }
    }

    @Test
    @Timeout(30)
    void queriesDuringRebuildAlwaysHitExactlyOneGeneration() throws Exception {
        AtomicInteger builds = new AtomicInteger();
        Supplier<AgentHandler> factory = () -> new TaggedHandler("v" + builds.incrementAndGet());
        ReloadableAgentHandler handler = ReloadableAgentHandler.wrap(factory);
        handler.start();

        int readerCount = 4;
        int queriesPerReader = 500;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(readerCount + 1, r -> {
            Thread t = new Thread(r, "test-concurrent");
            t.setDaemon(true);
            return t;
        });
        try {
            Future<?> rebuilder = pool.submit(() -> {
                try {
                    start.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int i = 0; i < 20; i++) {
                    handler.rebuild();
                }
            });
            Future<?>[] readers = new Future<?>[readerCount];
            for (int r = 0; r < readerCount; r++) {
                readers[r] = pool.submit(() -> {
                    try {
                        start.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    for (int i = 0; i < queriesPerReader; i++) {
                        QueryResponse response = handler.query(request("r"));
                        assertThat(asTagMap(response)).containsKey("tag");
                    }
                });
            }
            start.countDown();
            rebuilder.get(20, TimeUnit.SECONDS);
            for (Future<?> reader : readers) {
                reader.get(20, TimeUnit.SECONDS);
            }
            // No request was lost, none threw, and the generation advanced
            // monotonically to the final build count.
            assertThat(handler.currentGeneration()).isEqualTo(builds.get());
        } finally {
            pool.shutdownNow();
            handler.stop();
        }
    }

    @Test
    void stopIsIdempotentAndDisablesDispatch() {
        TaggedHandler first = new TaggedHandler("v1");
        ReloadableAgentHandler handler = ReloadableAgentHandler.wrap(() -> first);
        handler.start();
        handler.stop();
        handler.stop();
        assertThat(first.stops).hasValue(1);
        assertThat(handler.activeDelegate()).isNull();
        assertThat(handler.currentGeneration()).isEqualTo(0);
    }
}
