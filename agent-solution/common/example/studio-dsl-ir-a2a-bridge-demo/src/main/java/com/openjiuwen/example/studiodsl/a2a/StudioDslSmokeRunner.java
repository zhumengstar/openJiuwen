/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.a2a;

import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Optional in-process Handler smoke after runtime lifecycle is ready
 * ({@code DEMO_SMOKE=true}). Does not close the context here — {@link
 * StudioDslIrA2aBridgeApplication#main} shuts down after {@code SpringApplication.run} returns.
 *
 * @since 0.1.1
 */
@Component
@ConditionalOnProperty(
        prefix = "openjiuwen.demo.studio-dsl",
        name = "smoke-on-startup",
        havingValue = "true")
public class StudioDslSmokeRunner {
    private static final Logger LOG = Logger.getLogger(StudioDslSmokeRunner.class.getName());

    /** Success markers expected in Chinese LLM reply (IR system prompt). */
    private static final String MARKER_BALANCE = "余额";
    private static final String MARKER_INQUIRY = "查账";

    private final AgentHandler handler;
    private final StudioDslDemoProperties demoProperties;

    /**
     * Creates smoke runner wired to the Handler bean.
     *
     * @param handler FEAT-002 AgentHandler
     * @param demoProperties demo toggles and query text
     */
    public StudioDslSmokeRunner(AgentHandler handler, StudioDslDemoProperties demoProperties) {
        this.handler = handler;
        this.demoProperties = demoProperties;
    }

    /**
     * Runs stream + query smoke after ApplicationReady (no context close in this callback).
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        String query = demoProperties.getSmokeQuery();
        LOG.log(Level.INFO, "smoke query={0}", query);
        String streamDump = runStreamQuery(query);
        String queryDump = runQuery(query);
        assertBalanceReply(streamDump, queryDump);
        LOG.log(Level.INFO, "OK: balance-inquiry smoke via agent-service-app Handler succeeded");
    }

    /**
     * Invokes Handler.streamQuery and dumps chunks.
     *
     * @param query user message
     * @return chunk dump text
     */
    private String runStreamQuery(String query) {
        ServeRequest request = newServeRequest(query, true);
        CollectingObserver observer = new CollectingObserver();
        handler.streamQuery(request, observer);
        if (observer.error().get() != null) {
            throw new IllegalStateException(
                    "handler.streamQuery failed", observer.error().get());
        }
        List<QueryChunk> chunks = observer.chunks();
        String streamDump = dumpChunks(chunks);
        if (LOG.isLoggable(Level.INFO)) {
            LOG.log(
                    Level.INFO,
                    "stream chunks={0} dump={1}",
                    new Object[] {chunks.size(), streamDump});
        }
        return streamDump;
    }

    /**
     * Invokes Handler.query and stringifies the result.
     *
     * @param query user message
     * @return query result dump
     */
    private String runQuery(String query) {
        QueryResponse response = handler.query(newServeRequest(query, false));
        String queryDump = String.valueOf(response == null ? "" : response.getResult());
        if (LOG.isLoggable(Level.INFO)) {
            LOG.log(Level.INFO, "query result={0}", queryDump);
        }
        return queryDump;
    }

    /**
     * Builds a ServeRequest for smoke.
     *
     * @param query user message
     * @param stream whether stream mode
     * @return serve request
     */
    private static ServeRequest newServeRequest(String query, boolean stream) {
        ServeRequest request = new ServeRequest();
        String prefix = stream ? "balance-demo-" : "balance-demo-q-";
        request.setConversationId(prefix + System.currentTimeMillis());
        request.setUserId("demo-user");
        request.setSpaceId("default");
        request.setStream(stream);
        request.setMessages(List.of(Map.of("role", "user", "content", query)));
        return request;
    }

    /**
     * Asserts LLM reply contains expected balance-inquiry markers.
     *
     * @param streamDump stream dump
     * @param queryDump query dump
     */
    private static void assertBalanceReply(String streamDump, String queryDump) {
        String combined = streamDump + System.lineSeparator() + queryDump;
        if (!combined.contains(MARKER_BALANCE) && !combined.contains(MARKER_INQUIRY)) {
            throw new IllegalStateException(
                    "expected LLM balance-inquiry reply markers, got: " + combined);
        }
    }

    /**
     * Formats chunk type/data lines.
     *
     * @param chunks collected chunks
     * @return dump text
     */
    private static String dumpChunks(List<QueryChunk> chunks) {
        StringBuilder sb = new StringBuilder();
        String nl = System.lineSeparator();
        for (QueryChunk chunk : chunks) {
            sb.append(chunk.getType()).append('=').append(chunk.getData()).append(nl);
        }
        return sb.toString();
    }

    /**
     * Collects stream chunks and the first error.
     */
    private static final class CollectingObserver implements QueryStreamObserver {
        private final List<QueryChunk> chunks = new ArrayList<>();
        private final AtomicReference<Throwable> error = new AtomicReference<>();

        @Override
        public void onNext(QueryChunk chunk) {
            chunks.add(chunk);
        }

        @Override
        public void onError(Throwable t) {
            error.set(t);
        }

        @Override
        public void onComplete() {
            return;
        }

        /**
         * Collected chunks.
         *
         * @return chunk list
         */
        private List<QueryChunk> chunks() {
            return chunks;
        }

        /**
         * First stream error if any.
         *
         * @return error holder
         */
        private AtomicReference<Throwable> error() {
            return error;
        }
    }
}
