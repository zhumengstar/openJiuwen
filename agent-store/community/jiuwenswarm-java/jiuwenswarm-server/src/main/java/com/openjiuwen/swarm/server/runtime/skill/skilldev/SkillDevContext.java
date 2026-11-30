/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * SkillDev per-stage execution context.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/context.py}
 * (114 lines). The class holds references to {@code SkillDevDeps}
 * (already ported) and a typed {@link SkillDevState} (also already
 * ported) so the stage handlers can read/write state via the same
 * schema the Python side uses. The {@code emit} helper pushes events
 * onto a {@link BlockingQueue} which the runtime-side pipeline
 * consumes; the queue is the same shape as Python's
 * {@code asyncio.Queue} so callers can keep their existing put/get
 * protocol.</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Constructor + state + workspace + emit(): migrated.</li>
 *   <li>{@code createStageAgent}: blocked (depends on the agent-core
 *       SDK create_deep_agent / subagent builders that are not in
 *       agent-core-java 0.1.15).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class SkillDevContext {

    private static final Logger LOG = LoggerFactory.getLogger(SkillDevContext.class);

    private final String taskId;
    private final SkillDevDeps deps;
    private final SkillDevState state;
    private final Path workspace;
    private final BlockingQueue<Map<String, Object>> eventQueue;

    public SkillDevContext(String taskId,
                           SkillDevDeps deps,
                           SkillDevState state,
                           Path workspace,
                           BlockingQueue<Map<String, Object>> eventQueue) {
        this.taskId = taskId;
        this.deps = deps;
        this.state = state;
        this.workspace = workspace;
        this.eventQueue = eventQueue;
    }

    public String getTaskId() {
        return taskId;
    }

    public SkillDevDeps getDeps() {
        return deps;
    }

    public SkillDevState getState() {
        return state;
    }

    public Path getWorkspace() {
        return workspace;
    }

    /**
     * Push an event onto the pipeline event queue. Mirrors Python's
     * {@code emit}.
     *
     * <p>The {@code payload} map is enriched with the {@code task_id}
     * so downstream consumers can dispatch without an out-of-band
     * association. Returns a {@link CompletionStage} that completes
     * when the event has been put on the queue, so callers can chain
     * follow-up work in a fluent pipeline (matching the
     * {@code await ctx.emit(...)} pattern from Python).</p>
     */
    public CompletionStage<Void> emit(SkillDevEnums.SkillDevEventType eventType, Map<String, Object> payload) {
        Map<String, Object> enriched = new LinkedHashMap<>();
        enriched.put("task_id", taskId);
        enriched.put("seq", state.nextEventSequence());
        if (payload != null) {
            enriched.putAll(payload);
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("event_type", eventType.typeName());
        event.put("task_id", taskId);
        event.put("payload", enriched);
        try {
            eventQueue.put(event);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            LOG.warn("[SkillDevContext] emit interrupted: {}", ex.getMessage());
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.completedFuture(null);
    }
}
