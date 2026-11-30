/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.runtime.agent;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.extensions.trajectory.StreamFrameRecord;
import com.openjiuwen.extensions.trajectory.TrajectoryObservability;
import com.openjiuwen.extensions.trajectory.TrajectoryRail;
import com.openjiuwen.extensions.trajectory.TrajectorySpanContext;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler;
import com.openjiuwen.service.adapters.agentcore.external.ExternalSvcAdapterRegistrar;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.swarm.agents.harness.AgentObservability;
import com.openjiuwen.swarm.common.trajectory.TrajectoryRuntime;
import com.openjiuwen.swarm.server.e2a.QueryChunkEventMapper;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/** Seeds a newly created Core conversation from Swarm's persisted history. */
public final class HistoryAwareCoreAgentHandler extends JiuwenCoreAgentHandler {
    private final DeepAgent agent;
    private final TrajectoryRail trajectoryRail;
    private final java.util.concurrent.atomic.AtomicBoolean closed =
            new java.util.concurrent.atomic.AtomicBoolean();

    public HistoryAwareCoreAgentHandler(DeepAgent agent) {
        this(agent, ExternalSvcAdapterRegistrar.noop());
    }

    public HistoryAwareCoreAgentHandler(DeepAgent agent, ExternalSvcAdapterRegistrar registrar) {
        this(agent, registrar, null);
    }

    /**
     * Creates a pool-owned agent without giving it ownership of the global Runner.
     *
     * @param agent independently owned agent and tools
     * @param lifecycle process owner, shared across pool generations
     */
    public HistoryAwareCoreAgentHandler(DeepAgent agent, PooledCoreRunnerLifecycle lifecycle) {
        this(agent, lifecycle, null);
    }

    /**
     * Creates a pool-owned agent that also produces trajectory spans.
     *
     * @param agent independently owned agent and tools
     * @param lifecycle process owner, shared across pool generations
     * @param trajectoryRail rail producing inference/tool spans, or null
     */
    public HistoryAwareCoreAgentHandler(DeepAgent agent, PooledCoreRunnerLifecycle lifecycle,
                                        TrajectoryRail trajectoryRail) {
        super(agent);
        this.agent = agent;
        this.trajectoryRail = trajectoryRail;
        boolean attached = false;
        try {
            lifecycle.attach(this);
            attached = true;
        } finally {
            if (!attached) {
                agent.close();
            }
        }
    }

    private HistoryAwareCoreAgentHandler(DeepAgent agent, ExternalSvcAdapterRegistrar registrar,
                                         TrajectoryRail trajectoryRail) {
        super(agent, registrar);
        this.agent = agent;
        this.trajectoryRail = trajectoryRail;
    }

    /** Releases only this agent's tools; hosted Runner shutdown belongs to the process owner. */
    @Override
    public void stop() {
        if (closed.compareAndSet(false, true)) {
            try {
                agent.close();
            } finally {
                super.stop();
            }
        }
    }

    @Override
    public QueryResponse query(ServeRequest request) {
        restoreHistory(request);
        AgentObservability.syncAgentObservability(false);
        AgentObservability.RunSpanHandle runSpan = openRunSpan(request);
        try {
            QueryResponse response = super.query(request);
            AgentObservability.closeAgentRunSpan(runSpan, conversationId(request), null);
            return response;
        } catch (RuntimeException ex) {
            AgentObservability.closeAgentRunSpan(runSpan, conversationId(request), null, ex);
            throw ex;
        } finally {
            unbindRail();
        }
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        restoreHistory(request);
        AgentObservability.syncAgentObservability(false);
        AgentObservability.RunSpanHandle runSpan = openRunSpan(request);
        try {
            super.streamQuery(request, streamFrameObserver(conversationId(request), observer));
            AgentObservability.closeAgentRunSpan(runSpan, conversationId(request), null);
        } catch (RuntimeException ex) {
            AgentObservability.closeAgentRunSpan(runSpan, conversationId(request), null, ex);
            throw ex;
        } finally {
            unbindRail();
        }
    }

    private AgentObservability.RunSpanHandle openRunSpan(ServeRequest request) {
        if (trajectoryRail == null) {
            return null;
        }
        String sessionId = conversationId(request);
        AgentObservability.RunSpanHandle runSpan = AgentObservability.openAgentRunSpan(
                sessionId, workMode(request), requestId(request));
        if (runSpan != null) {
            trajectoryRail.bindSession(agent, runSpan.runSpan());
        }
        return runSpan;
    }

    private void unbindRail() {
        if (trajectoryRail != null) {
            trajectoryRail.unbindSession(agent);
        }
    }

    private QueryStreamObserver streamFrameObserver(String sessionId,
                                                    QueryStreamObserver delegate) {
        if (trajectoryRail == null || !TrajectoryRuntime.isEnabled()) {
            return delegate;
        }
        AtomicLong frameSequence = new AtomicLong();
        return new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                publishStreamFrames(sessionId, chunk, frameSequence);
                delegate.onNext(chunk);
            }

            @Override
            public void onError(Throwable error) {
                delegate.onError(error);
            }

            @Override
            public void onComplete() {
                delegate.onComplete();
            }

            @Override
            public boolean isCancelled() {
                return delegate.isCancelled();
            }
        };
    }

    private void publishStreamFrames(String sessionId, QueryChunk chunk,
                                     AtomicLong frameSequence) {
        if (chunk == null || QueryChunk.TYPE_INTERRUPT.equals(chunk.getType())
                || QueryChunk.TYPE_ERROR.equals(chunk.getType())) {
            return;
        }
        TrajectorySpanContext.LlmSpanState state =
                TrajectorySpanContext.currentLlmSpanStateForSession(sessionId).orElse(null);
        if (state == null) {
            return;
        }
        String dataType = chunk.getData() instanceof Map<?, ?> map
                && map.get("type") instanceof String type ? type : "";
        if ("llm_reasoning".equals(dataType)) {
            String reasoning = extractReasoning(chunk.getData());
            if (!reasoning.isEmpty()) {
                publishFrame(sessionId, state, frameSequence.incrementAndGet(),
                        StreamFrameRecord.KIND_REASONING_DELTA, reasoning, null, null, null);
            }
            return;
        }
        String text = QueryChunkEventMapper.extractText(chunk.getData());
        if (!text.isEmpty() && !"answer".equals(dataType)) {
            publishFrame(sessionId, state, frameSequence.incrementAndGet(),
                    StreamFrameRecord.KIND_TEXT_DELTA, text, null, null, null);
        }
    }

    private static void publishFrame(String sessionId, TrajectorySpanContext.LlmSpanState state,
                                     long sequence, String kind, String text, String toolCallId,
                                     String toolName, String argumentsDelta) {
        if (!TrajectoryObservability.isAvailable()) {
            return;
        }
        var spanContext = state.span().getSpanContext();
        TrajectoryObservability.active().getSpanRecordProcessor().publishStreamFrame(
                new StreamFrameRecord(spanContext.getTraceId(), spanContext.getSpanId(),
                        com.openjiuwen.swarm.common.trajectory.TrajectoryStore.SubjectIds.MAIN,
                        sequence, kind, System.currentTimeMillis() * 1_000_000L, text,
                        toolCallId, toolName, argumentsDelta));
    }

    private static String extractReasoning(Object data) {
        if (data instanceof Map<?, ?> map) {
            Object payload = map.get("payload");
            if (payload instanceof Map<?, ?> payloadMap) {
                return firstText(payloadMap);
            }
            return firstText(map);
        }
        return "";
    }

    private static String firstText(Map<?, ?> map) {
        for (String key : List.of("content", "text", "reasoning_content", "reasoning")) {
            Object value = map.get(key);
            if (value instanceof String text && !text.isEmpty()) {
                return text;
            }
        }
        return "";
    }

    private static String conversationId(ServeRequest request) {
        return request != null ? request.getConversationId() : null;
    }

    private static String workMode(ServeRequest request) {
        if (request != null && request.getMetadata() != null
                && request.getMetadata().get("work_mode") instanceof String mode
                && !mode.isBlank()) {
            return mode;
        }
        return "work";
    }

    private static String requestId(ServeRequest request) {
        if (request != null && request.getMetadata() != null
                && request.getMetadata().get("request_id") != null) {
            return String.valueOf(request.getMetadata().get("request_id"));
        }
        return java.util.UUID.randomUUID().toString();
    }

    @Override
    protected Iterator<Object> executeAgentStreaming(Map<String, Object> inputs, Object session,
            List<StreamMode> streamModes) {
        if (inputs.get("query") instanceof InteractiveInput) {
            // Core 0.1.17's synchronous stream-resume wrapper restores its old
            // session snapshot after invoke, losing a newly raised interruption.
            // Invoke owns the current state; Rail events still use the resume bridge.
            return resumedOutput(executeAgent(inputs, session));
        }
        return super.executeAgentStreaming(inputs, session, streamModes);
    }

    static Iterator<Object> resumedOutput(Object result) {
        if (result instanceof Map<?, ?> map) {
            if ("interrupt".equals(map.get("result_type"))) {
                if (!(map.get("state") instanceof List<?> states) || states.isEmpty()) {
                    throw new IllegalStateException("Core resume returned an interruption without state");
                }
                // Preserve Runtime's typed notification for pool cleanup and
                // consumers that do not subscribe to the live Rail bridge.
                return new ArrayList<Object>(states).iterator();
            }
            if ("error".equals(map.get("result_type"))) {
                return List.<Object>of(new OutputSchema("error", 0, map)).iterator();
            }
        }
        return List.of(java.util.Objects.requireNonNull(result, "Core resume returned no result")).iterator();
    }

    synchronized void restoreHistory(ServeRequest request) {
        List<Map<String, Object>> messages = request.getMessages();
        String sessionId = request.getConversationId();
        if (sessionId == null || sessionId.isBlank() || messages == null || messages.size() < 2
                || request.getMetadata().containsKey("runtime.remoteToolResults")) {
            return;
        }
        if (!(agent.reactAgent() instanceof ReActAgent react)) {
            throw new IllegalStateException("Core runtime does not expose a restorable conversation");
        }
        ModelContext context = react.getContextEngine().getContext(null, sessionId);
        if (context != null && context.length() > 0) {
            return;
        }
        List<BaseMessage> history = new ArrayList<>();
        // Core consumes lastUserQuery separately; adding it here would duplicate the current turn.
        for (Map<String, Object> message : messages.subList(0, messages.size() - 1)) {
            String content = String.valueOf(message.getOrDefault("content", ""));
            switch (String.valueOf(message.get("role"))) {
                case "user" -> history.add(new UserMessage(content));
                case "assistant" -> {
                    AssistantMessage assistant = new AssistantMessage(content);
                    if (message.get("tool_calls") instanceof List<?> calls) {
                        assistant.setToolCallsRaw(calls);
                    }
                    if (message.get("reasoning_content") instanceof String reasoning) {
                        assistant.setReasoningContent(reasoning);
                    }
                    history.add(assistant);
                }
                case "tool" -> history.add(new ToolMessage(content,
                        String.valueOf(message.get("tool_call_id"))));
                default -> { /* Persisted history cannot replace the runtime system prompt. */ }
            }
        }
        if (context == null) {
            context = react.initContext(AgentSession.createAgentSession(sessionId, null, react.getCard()));
        }
        context.addMessages(history).toCompletableFuture().join();
    }
}
