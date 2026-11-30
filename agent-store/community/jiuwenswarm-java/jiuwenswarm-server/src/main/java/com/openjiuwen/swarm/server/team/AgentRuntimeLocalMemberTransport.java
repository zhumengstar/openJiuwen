/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.team;

import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;
import com.openjiuwen.swarm.agents.harness.common.rails.ResumedToolEvents;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamMemberTransport;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamFailureDiagnostic;
import com.openjiuwen.swarm.agents.harness.team.TeamModelPromptContext;
import com.openjiuwen.swarm.agents.harness.team.TeamModelPromptContextRegistry;
import com.openjiuwen.swarm.server.e2a.QueryChunkEventMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Local team-member transport backed by the public Agent Runtime serve boundary. */
public final class AgentRuntimeLocalMemberTransport implements TeamMemberTransport, AutoCloseable {
    private final ServeOrchestrator orchestrator;
    private final ScopedTeamToolRuntime teamTools;
    private final Map<String, TeamToolApproval> approvals = new ConcurrentHashMap<>();
    private final Set<CompletableFuture<Outcome>> invocations = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final ThreadPoolExecutor resumptions;

    public AgentRuntimeLocalMemberTransport(ServeOrchestrator orchestrator) {
        this(orchestrator, null);
    }

    public AgentRuntimeLocalMemberTransport(ServeOrchestrator orchestrator, ScopedTeamToolRuntime teamTools) {
        this.orchestrator = java.util.Objects.requireNonNull(orchestrator, "orchestrator");
        this.teamTools = teamTools;
        AtomicInteger threadIds = new AtomicInteger();
        this.resumptions = new ThreadPoolExecutor(4, 16, 30, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(128), task -> {
                    Thread thread = new Thread(task, "team-approval-resume-" + threadIds.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        this.resumptions.allowCoreThreadTimeOut(true);
    }

    /**
     * Consumes one explicit WebUI card answer, never an ordinary chat message.
     *
     * @param sessionId authorized parent session
     * @param answers card-bound WebUI answers
     * @return whether a matching outstanding card accepted the answer exactly once
     */
    public boolean submitApproval(String sessionId, Object answers) {
        if (!(answers instanceof List<?> list) || list.size() != 1
                || !(list.get(0) instanceof Map<?, ?> answer)
                || !(answer.get("card_id") instanceof String cardId)) {
            return false;
        }
        TeamToolApproval pending = approvals.get(cardId);
        return pending != null && pending.respond(sessionId, answers);
    }

    /** Cancels owned pending approvals and drains the bounded resumption executor. */
    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            List.copyOf(invocations).forEach(result -> result.cancel(true));
            resumptions.shutdownNow();
            try {
                if (!resumptions.awaitTermination(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Team approval resumptions did not stop");
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted draining team resumptions", error);
            }
        }
    }

    @Override
    public String type() {
        return "local";
    }

    @Override
    public CompletableFuture<Outcome> invoke(Request request, EventSink events) {
        if (closed.get()) {
            return CompletableFuture.failedFuture(new IllegalStateException("Local team transport is closed"));
        }
        QueryChunkEventMapper mapper = new QueryChunkEventMapper(0, "", request.sessionId());
        AtomicBoolean terminal = new AtomicBoolean();
        String conversationId = request.sessionId() + "-team-" + request.memberId();
        ServeRequest serve = toServeRequest(request, conversationId);
        CompletableFuture<Outcome> result = new CompletableFuture<>();
        ScopedTeamToolRuntime.ScopeHandle toolScope = teamTools == null ? null : teamTools.openScope(
                conversationId, request.sessionId(), request.teamId(), request.memberId(),
                text(request.metadata().get("member_role"), "teammate"), request.permissions());
        TeamModelPromptContextRegistry.ScopeHandle promptScope;
        try {
            promptScope = TeamModelPromptContextRegistry.open(
                    new TeamModelPromptContext(conversationId, request.sessionId(), request.teamId(),
                            request.memberId(), text(request.metadata().get("member_role"), "teammate"),
                            request.permissions(), request.metadata()));
        } catch (RuntimeException error) {
            if (toolScope != null) {
                toolScope.close();
            }
            throw error;
        }
        // Complete a separate future only after cleanup. Cancelling a dependent
        // whenComplete stage would otherwise skip its cleanup action entirely.
        CompletableFuture<Outcome> released = new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                return result.cancel(mayInterruptIfRunning);
            }
        };
        result.whenComplete((outcome, error) -> {
            invocations.remove(result);
            if (toolScope != null) {
                toolScope.close();
            }
            promptScope.close();
            if (result.isCancelled() && terminal.compareAndSet(false, true)) {
                orchestrator.cancelActive(conversationId);
            }
            if (error == null) {
                released.complete(outcome);
            } else {
                released.completeExceptionally(error);
            }
        });
        invocations.add(result);
        if (closed.get()) {
            result.cancel(true);
            return released;
        }
        stream(request, events, serve, mapper, terminal, result);
        return released;
    }

    private void stream(Request request, EventSink events, ServeRequest serve, QueryChunkEventMapper mapper,
            AtomicBoolean terminal, CompletableFuture<Outcome> result) {
        if (result.isDone()) {
            return;
        }
        CompletableFuture<Void> returned = new CompletableFuture<>();
        Object resumeOwner = new Object();
        try {
            QueryStreamObserver observer = new QueryStreamObserver() {
                private final List<Object> interrupts = new java.util.ArrayList<>();
                private final AtomicBoolean completed = new AtomicBoolean();

                @Override
                public void onNext(QueryChunk chunk) {
                    if (terminal.get() || result.isCancelled()) {
                        return;
                    }
                    if (QueryChunk.TYPE_INTERRUPT.equals(chunk.getType())
                            || chunk.getData() instanceof Map<?, ?> data
                                    && "permission.awaiting".equals(data.get("type"))) {
                        interrupts.add(chunk.getData());
                        return;
                    }
                    if (QueryChunk.TYPE_ERROR.equals(chunk.getType())) {
                        completeFailure(chunk.getData() == null ? "Local member failed" : String.valueOf(chunk.getData()));
                        return;
                    }
                    mapper.visibleEvents(chunk).forEach(event -> events.emit(toTeamEvent(event)));
                }

                @Override
                public void onError(Throwable error) {
                    completeFailure(error == null ? "Local member failed" : error.getMessage());
                }

                @Override
                public void onComplete() {
                    if (!completed.compareAndSet(false, true) || result.isDone()) {
                        return;
                    }
                    if (!interrupts.isEmpty()) {
                        try {
                            TeamToolApproval pending = TeamToolApproval.from(request.sessionId(), interrupts, mapper);
                            awaitApproval(pending, request, events, serve, mapper, terminal, result, returned);
                        } catch (IllegalArgumentException error) {
                            orchestrator.resetConversation(serve.getConversationId());
                            completeFailure(error.getMessage());
                        }
                    } else if (terminal.compareAndSet(false, true)) {
                        returned.thenRun(() -> result.complete(new Outcome("completed", mapper.text(), "", "", "")));
                    }
                }

                @Override
                public boolean isCancelled() {
                    return result.isCancelled();
                }

                private void completeFailure(String message) {
                    if (terminal.compareAndSet(false, true)) {
                        returned.thenRun(() -> result.complete(Outcome.failed("LOCAL_AGENT_FAILED",
                                TeamFailureDiagnostic.message(message), "")));
                    }
                }
            };
            if (serve.getMetadata().containsKey("runtime.remoteToolResults")) {
                ResumedToolEvents.bind(serve.getConversationId(), resumeOwner,
                        event -> observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, event)));
            }
            orchestrator.streamQuery(serve, observer);
        } catch (RuntimeException error) {
            if (terminal.compareAndSet(false, true)) {
                returned.thenRun(() -> result.completeExceptionally(error));
            }
        } finally {
            ResumedToolEvents.unbind(serve.getConversationId(), resumeOwner);
            // prepareTask/completeTask must have released the pool lease before resuming.
            returned.complete(null);
        }
    }

    private void awaitApproval(TeamToolApproval pending, Request request, EventSink events, ServeRequest serve,
            QueryChunkEventMapper mapper, AtomicBoolean terminal, CompletableFuture<Outcome> result,
            CompletableFuture<Void> returned) {
        approvals.put(pending.cardId(), pending);
        result.whenComplete((outcome, error) -> {
            approvals.remove(pending.cardId(), pending);
            if (result.isCancelled() || error != null || !pending.answer().isDone()) {
                orchestrator.resetConversation(serve.getConversationId());
            }
            pending.answer().cancel(false);
        });
        pending.answer().orTimeout(10, TimeUnit.MINUTES).thenCombine(returned, (answer, ignored) -> answer)
                .whenComplete((answer, error) -> {
                    approvals.remove(pending.cardId(), pending);
                    if (result.isDone()) {
                        return;
                    }
                    if (error != null) {
                        orchestrator.resetConversation(serve.getConversationId());
                        terminal.set(true);
                        result.complete(Outcome.failed("APPROVAL_EXPIRED", "Tool approval expired", ""));
                        return;
                    }
                    ServeRequest resumed = toServeRequest(request, serve.getConversationId());
                    resumed.setMessages(List.of());
                    Map<String, Object> metadata = new LinkedHashMap<>(resumed.getMetadata());
                    metadata.put("runtime.remoteToolResults", answer);
                    resumed.setMetadata(metadata);
                    try {
                        resumptions.execute(() -> stream(request, events, resumed, mapper, terminal, result));
                    } catch (RejectedExecutionException failure) {
                        result.cancel(true);
                    }
                });
        events.emit(new TransportEvent("team.member.approval", pending.event(request.memberId())));
    }

    private static String text(Object value, String fallback) {
        return value == null || String.valueOf(value).isBlank() ? fallback : String.valueOf(value).strip();
    }

    private static ServeRequest toServeRequest(Request request, String conversationId) {
        ServeRequest serve = new ServeRequest();
        serve.setConversationId(conversationId);
        serve.setTenantId(request.tenantId());
        serve.setUserId(request.tenantId());
        serve.setStream(true);
        serve.setMessages(List.of(Map.of("role", "user", "content", request.prompt())));
        Map<String, Object> metadata = new LinkedHashMap<>(request.metadata());
        metadata.put("session_id", request.sessionId());
        metadata.put("team_id", request.teamId());
        metadata.put("parent_task_id", request.parentTaskId());
        metadata.put("member_id", request.memberId());
        metadata.put("request_id", request.requestId());
        metadata.put("stream_id", request.streamId());
        metadata.put("delegated_tools", request.permissions().tools());
        metadata.put("delegated_read_roots", request.permissions().readRoots());
        metadata.put("delegated_write_roots", request.permissions().writeRoots());
        metadata.put("delegated_network_hosts", request.permissions().networkHosts());
        metadata.put("delegated_skills", request.permissions().skills());
        metadata.put("delegated_models", request.permissions().models());
        metadata.put("delegated_credential_names", request.permissions().credentials());
        serve.setMetadata(metadata);
        return serve;
    }

    private static TransportEvent toTeamEvent(Map<String, Object> source) {
        Map<String, Object> payload = new LinkedHashMap<>(source);
        String chatType = String.valueOf(payload.remove("event_type"));
        String type = switch (chatType) {
            case "chat.delta" -> "team.message.delta";
            case "chat.reasoning" -> "team.member.reasoning";
            case "chat.tool_call" -> "team.member.tool_call";
            case "chat.tool_result" -> "team.member.tool_result";
            case "chat.file" -> "team.member.file";
            default -> "team.member.event";
        };
        return new TransportEvent(type, payload);
    }
}
