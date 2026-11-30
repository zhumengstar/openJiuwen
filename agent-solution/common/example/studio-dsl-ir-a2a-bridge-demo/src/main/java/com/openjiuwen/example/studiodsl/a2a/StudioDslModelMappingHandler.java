/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.a2a;

import com.openjiuwen.core.application.workflow.WorkflowAgent;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.studio.dsl.ir.IrCrossCuttingConfig;
import com.openjiuwen.studio.dsl.ir.IrCrossCuttingIoTrace;
import com.openjiuwen.studio.dsl.ir.IrModelMapping;
import com.openjiuwen.studio.dsl.ir.StudioDslIoTraceAppLog;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * FEAT-002 Handler that applies Path A {@link IrModelMapping} onto the request-scoped Agent
 * session before Runner creates the Workflow session / invoke.
 *
 * <p>Forces {@link #useRequestScopedSession} so {@link #runnerSession} returns an
 * {@link AgentSessionApi} (WorkflowAgent has a card; default would only pass a String id and
 * defer session creation to Runner). Applies mapping again in {@link #executeAgent} /
 * {@link #executeAgentStreaming} immediately before {@code Runner.runAgent*} —
 * still before {@code createWorkflowSession} copies Agent global.
 *
 * <p>Also merges optional {@code metadata.inputs} business fields into Runner inputs (phase-1
 * multi-field Start support without changing {@code agent-runtime-java}).
 *
 * <p>When IR {@code ioLogLevel} is active, streaming requests {@link StreamMode#TRACE} so core
 * creates a Tracer and reports node inputs/outputs (FEAT-031 §4.2 / L2 #11). TRACE payloads are
 * also mirrored to the application logger ({@link StudioDslIoTraceAppLog}) so {@code host.log} /
 * {@code docker logs} can search canaries without changing agent-core-java.
 *
 * @since 0.1.1
 */
final class StudioDslModelMappingHandler extends JiuwenCoreAgentHandler {
    private static final ThreadLocal<ServeRequest> CURRENT_REQUEST = new ThreadLocal<>();

    /** Path A model mapping from assemble result. */
    private final IrModelMapping modelMapping;

    /** Assembled IR cross-cutting config (I/O log level, stream flags). */
    private final IrCrossCuttingConfig crossCutting;

    /**
     * Create a Handler that injects Path A model mapping onto each request session.
     *
     * @param agent assembled WorkflowAgent
     * @param modelMapping Path A mapping from assemble result
     * @param crossCutting assembled cross-cutting config from IR
     */
    StudioDslModelMappingHandler(
            WorkflowAgent agent, IrModelMapping modelMapping, IrCrossCuttingConfig crossCutting) {
        super(agent);
        this.modelMapping = modelMapping;
        this.crossCutting = crossCutting;
    }

    @Override
    public QueryResponse query(ServeRequest request) {
        if (!IrCrossCuttingIoTrace.isEnabled(crossCutting)) {
            CURRENT_REQUEST.set(request);
            try {
                return super.query(request);
            } finally {
                CURRENT_REQUEST.remove();
            }
        }
        // invoke() never requests TRACE; drain streaming with TRACE so Tracer is created.
        return queryViaIoTraceStreaming(request);
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        CURRENT_REQUEST.set(request);
        try {
            super.streamQuery(request, observer);
        } finally {
            CURRENT_REQUEST.remove();
        }
    }

    @Override
    protected boolean useRequestScopedSession(ServeRequest request) {
        return true;
    }

    @Override
    protected Object runnerSession(ServeRequest request) {
        Object session = super.runnerSession(request);
        applyMapping(session);
        return session;
    }

    @Override
    protected Object executeAgent(Map<String, Object> inputs, Object session) {
        ServeRequestInputsMerge.mergeInto(inputs, CURRENT_REQUEST.get());
        applyMapping(session);
        return super.executeAgent(inputs, session);
    }

    @Override
    protected Iterator<Object> executeAgentStreaming(
            Map<String, Object> inputs, Object session, List<StreamMode> streamModes) {
        ServeRequestInputsMerge.mergeInto(inputs, CURRENT_REQUEST.get());
        applyMapping(session);
        Iterator<Object> source =
                super.executeAgentStreaming(inputs, session, streamModesFor(streamModes));
        return StudioDslIoTraceAppLog.loggingIterator(source, crossCutting);
    }

    /**
     * Merges TRACE into requested modes when IR {@code ioLogLevel} is active.
     *
     * @param requested modes from the runtime entry (may be null)
     * @return modes passed to Runner streaming
     */
    List<StreamMode> streamModesFor(List<StreamMode> requested) {
        return IrCrossCuttingIoTrace.ensureTraceModes(crossCutting, requested);
    }

    /**
     * Runs streaming with TRACE and maps the last non-trace payload to {@link QueryResponse}.
     *
     * @param request serve request
     * @return query response built from OUTPUT-like chunks
     */
    private QueryResponse queryViaIoTraceStreaming(ServeRequest request) {
        List<QueryChunk> chunks = new ArrayList<>();
        AtomicReference<Throwable> error = new AtomicReference<>();
        streamQuery(
                request,
                new QueryStreamObserver() {
                    @Override
                    public void onNext(QueryChunk chunk) {
                        chunks.add(chunk);
                    }

                    @Override
                    public void onError(Throwable err) {
                        error.set(err);
                    }

                    @Override
                    public void onComplete() {
                        // no-op
                    }
                });
        Throwable failure = error.get();
        if (failure != null) {
            if (failure instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("io-trace streaming query failed", failure);
        }
        return toQueryResponse(lastOutputPayload(chunks), request.getConversationId());
    }

    /**
     * Picks the last OUTPUT-shaped chunk (normalized {@code OutputSchema} has {@code index}).
     *
     * @param chunks collected stream chunks
     * @return payload for {@link #toQueryResponse}, or empty map when none
     */
    private static Object lastOutputPayload(List<QueryChunk> chunks) {
        Object lastOutput = Map.of();
        Object lastAny = Map.of();
        for (QueryChunk chunk : chunks) {
            if (chunk == null || chunk.getData() == null) {
                continue;
            }
            Object data = chunk.getData();
            lastAny = data;
            if (data instanceof Map<?, ?> map && map.containsKey("index")) {
                lastOutput = data;
            }
        }
        return lastOutput instanceof Map<?, ?> m && m.isEmpty() ? lastAny : lastOutput;
    }

    /**
     * Inject Path A model_map onto Agent global when session is an AgentSessionApi.
     *
     * @param session runner session object
     */
    private void applyMapping(Object session) {
        if (session instanceof AgentSessionApi agentSession && modelMapping != null) {
            modelMapping.applyToAgentSession(agentSession);
        }
    }
}
