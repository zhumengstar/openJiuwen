/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevEventType;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevStage;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.StageHandler.StageResult;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * SkillDev pipeline (deterministic state machine).
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/pipeline.py}. The
 * class drives the state machine from the current
 * {@code SkillDevState.stage} to the next suspension point or
 * terminal state, dispatching to the matching
 * {@link StageHandler} via {@link SkillDevStageTable}.</p>
 *
 * <p>The Python uses {@code async def run() -> AsyncIterator[SkillDevEvent]}
 * yielding events as they're emitted. The Java port uses
 * {@link CompletionStage} (per-stage callback chain); the
 * {@link SkillDevContext#emit} call (also returned as a
 * {@code CompletionStage<Void>}) is the natural way for the
 * pipeline to fan-out events to the runtime service consumer.</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Stage dispatch via {@link SkillDevStageTable}: done.</li>
 *   <li>Suspension-point set (PLAN_CONFIRM, REVIEW,
 *       DESC_OPTIMIZE_CONFIRM): done.</li>
 *   <li>{@code runOnce}: executes one stage; returns the next
 *       stage or terminal.</li>
 *   <li>{@code runUntilSuspension}: loops until a suspension
 *       point or terminal is hit.</li>
 *   <li>Error handling: stage set to {@code ERROR}, error
 *       message recorded, ERROR event emitted.</li>
 *   <li>Checkpoint persistence is injected by the owning service and runs at
 *       every stage, suspension, cancellation, and error boundary.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public class SkillDevPipeline {

    private static final Logger LOG = LoggerFactory.getLogger(SkillDevPipeline.class);

    /** Suspension points: pipeline pauses here for user input. */
    public static final Set<SkillDevStage> SUSPENSION_POINTS = EnumSet.of(
            SkillDevStage.PLAN_CONFIRM,
            SkillDevStage.REVIEW,
            SkillDevStage.DESC_OPTIMIZE_CONFIRM);

    private final String taskId;
    private final SkillDevState state;
    private final SkillDevDeps deps;
    private final BlockingQueue<Map<String, Object>> eventQueue;
    private final Function<String, Path> workspaceResolver;
    private final Consumer<SkillDevState> checkpoint;

    public SkillDevPipeline(String taskId,
                            SkillDevState state,
                            SkillDevDeps deps,
                            BlockingQueue<Map<String, Object>> eventQueue,
                            Function<String, Path> workspaceResolver) {
        this(taskId, state, deps, eventQueue, workspaceResolver, ignored -> { });
    }

    /** Create a pipeline with a durable checkpoint callback. */
    public SkillDevPipeline(String taskId,
                            SkillDevState state,
                            SkillDevDeps deps,
                            BlockingQueue<Map<String, Object>> eventQueue,
                            Function<String, Path> workspaceResolver,
                            Consumer<SkillDevState> checkpoint) {
        this.taskId = taskId;
        this.state = state;
        this.deps = deps;
        this.eventQueue = eventQueue;
        this.workspaceResolver = workspaceResolver;
        this.checkpoint = checkpoint;
    }

    public String getTaskId() {
        return taskId;
    }

    public SkillDevState getState() {
        return state;
    }

    /**
     * Return true if the current stage is a suspension point and
     * the pipeline should pause for user input.
     */
    public boolean isAtSuspension() {
        return SUSPENSION_POINTS.contains(state.stage());
    }

    /**
     * Execute one stage, update {@link SkillDevState#stage} to the
     * returned {@code next_stage}, and emit the standard
     * STAGE_CHANGED event around the dispatch. Mirrors Python's
     * per-iteration body inside {@code SkillDevPipeline.run}.
     */
    public CompletionStage<StageResult> runOnce() {
        SkillDevStage current = state.stage();
        if (current == SkillDevStage.COMPLETED || current == SkillDevStage.ERROR) {
            return CompletableFuture.completedFuture(new StageResult(current));
        }
        Class<? extends StageHandler> handlerCls = SkillDevStageTable.handlerFor(current);
        if (handlerCls == null) {
            String msg = "阶段 " + current.stageName() + " 没有对应的处理器";
            LOG.error("[Pipeline] {}", msg);
            markError(msg);
            return CompletableFuture.completedFuture(new StageResult(SkillDevStage.ERROR));
        }
        return emitStageChanged(current)
                .thenCompose(v -> {
                    try {
                        StageHandler handler = handlerCls.getDeclaredConstructor().newInstance();
                        Path workspace = workspaceResolver.apply(taskId);
                        SkillDevContext ctx = new SkillDevContext(taskId, deps, state,
                                workspace, eventQueue);
                        return handler.execute(ctx);
                    } catch (Exception ex) {
                        LOG.error("[Pipeline] 构造 handler 失败: {}", ex.getMessage());
                        return CompletableFuture.failedFuture(ex);
                    }
                })
                .handle((result, ex) -> {
                    if (ex != null) {
                        markError(ex.getMessage() != null ? ex.getMessage()
                                : ex.getClass().getSimpleName());
                        return new StageResult(SkillDevStage.ERROR);
                    }
                    if (state.cancelled()) {
                        state.setStage(SkillDevStage.ERROR).setError("cancelled by user").touch();
                        checkpoint.accept(state);
                        return new StageResult(SkillDevStage.ERROR);
                    }
                    state.setStage(result.nextStage()).touch();
                    checkpoint.accept(state);
                    return result;
                });
    }

    /**
     * Loop {@link #runOnce} until a suspension point is hit or
     * the state machine reaches {@code COMPLETED} / {@code ERROR}.
     * Mirrors Python's {@code run} loop.
     */
    public CompletionStage<SkillDevStage> runUntilSuspension() {
        return continueUntilSuspension();
    }

    /**
     * Move the state out of a suspension point. Mirrors Python's
     * {@code resume}: apply the user-supplied {@code data} to
     * update state (e.g. write a confirmed plan or feedback) and
     * then run the pipeline until the next suspension / terminal.
     */
    public CompletionStage<SkillDevStage> resume(Map<String, Object> data) {
        SkillDevStage current = state.stage();
        if (state.cancelled()) {
            state.setStage(SkillDevStage.ERROR).setError("cancelled by user").touch();
            checkpoint.accept(state);
            return CompletableFuture.completedFuture(SkillDevStage.ERROR);
        }
        if (!SUSPENSION_POINTS.contains(current)) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "阶段 " + current.stageName() + " 不是挂起点，无法调用 resume()"));
        }
        if (data != null) {
            applySuspensionData(current, data);
        }
        state.setStage(nextStage(current, data)).touch();
        checkpoint.accept(state);
        return runUntilSuspension();
    }

    private CompletionStage<SkillDevStage> continueUntilSuspension() {
        SkillDevStage current = state.stage();
        if (current == SkillDevStage.COMPLETED || current == SkillDevStage.ERROR
                || SUSPENSION_POINTS.contains(current)) {
            checkpoint.accept(state.touch());
            return CompletableFuture.completedFuture(current);
        }
        return runOnce().thenCompose(ignored -> continueUntilSuspension());
    }

    private static SkillDevStage nextStage(SkillDevStage suspension, Map<String, Object> data) {
        String action = data == null ? "" : String.valueOf(data.getOrDefault("action", ""));
        return switch (suspension) {
            case PLAN_CONFIRM -> SkillDevStage.GENERATE;
            case REVIEW -> "improve".equals(action) ? SkillDevStage.IMPROVE : SkillDevStage.PACKAGE;
            case DESC_OPTIMIZE_CONFIRM -> "optimize".equals(action)
                    ? SkillDevStage.DESC_OPTIMIZE : SkillDevStage.COMPLETED;
            default -> throw new IllegalArgumentException("Not a suspension point: " + suspension);
        };
    }

    private void applySuspensionData(SkillDevStage suspension, Map<String, Object> data) {
        switch (suspension) {
            case PLAN_CONFIRM -> {
                if (data.get("plan") instanceof Map<?, ?> plan) {
                    Map<String, Object> typedPlan = new LinkedHashMap<>();
                    plan.forEach((key, value) -> typedPlan.put(String.valueOf(key), value));
                    state.setPlan(typedPlan);
                }
                state.setPlanConfirmedAt(java.time.Instant.now().toString());
            }
            case REVIEW -> {
                Object feedback = data.get("feedback");
                if (feedback != null && !String.valueOf(feedback).isBlank()) {
                    java.util.List<Map<String, Object>> history = new java.util.ArrayList<>(
                            state.feedbackHistory() == null ? java.util.List.of() : state.feedbackHistory());
                    history.add(Map.of("iteration", state.iteration(), "feedback", String.valueOf(feedback)));
                    state.setFeedbackHistory(history);
                }
            }
            case DESC_OPTIMIZE_CONFIRM -> { }
            default -> throw new IllegalArgumentException("Not a suspension point: " + suspension);
        }
    }

    private CompletionStage<Void> emitStageChanged(SkillDevStage stage) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("task_id", taskId);
        payload.put("stage", stage.stageName());
        payload.put("iteration", state.iteration());
        payload.put("seq", state.nextEventSequence());
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", SkillDevEventType.STAGE_CHANGED.typeName());
        event.put("task_id", taskId);
        event.put("payload", payload);
        try {
            eventQueue.put(event);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        return CompletableFuture.completedFuture(null);
    }

    private void markError(String message) {
        LOG.error("[Pipeline] task_id={} stage={} error: {}",
                taskId, state.stage().stageName(), message);
        state.setStage(SkillDevStage.ERROR);
        state.setError(message);
        checkpoint.accept(state.touch());
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("task_id", taskId);
        payload.put("message", message);
        payload.put("seq", state.nextEventSequence());
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", SkillDevEventType.ERROR.typeName());
        event.put("task_id", taskId);
        event.put("payload", payload);
        try {
            eventQueue.put(event);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
