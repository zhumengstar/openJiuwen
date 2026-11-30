/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.auto_harness;

import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Scheduler for recurring auto-harness task execution.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.auto_harness.scheduler}.
 *
 * <p>Checks pending tasks every 60 seconds and executes those that are due.
 * Uses META_EVOLVE_PIPELINE for TUI channel tasks.
 *
 * <p>Risk decision 4: asyncio → synchronous Java. The Python scheduler uses
 * an asyncio event loop; here we use a {@link ScheduledExecutorService} with
 * a fixed 60-second poll cycle. Each task execution runs in a background
 * thread via the executor.
 *
 * <p>Risk decision 9: The service.run() streaming execution is stubbed
 * until agent-core-java's streaming pipeline interface is confirmed.
 */
public final class Scheduler {

    private static final Logger LOG = LoggerFactory.getLogger(Scheduler.class);
    private static final long POLL_INTERVAL_SECONDS = 60;

    private final Object service;
    private final TaskStore taskStore;
    private final ScheduledExecutorService executor;
    private ScheduledFuture<?> loopFuture;
    private final Map<String, Thread> runningExecutions = new ConcurrentHashMap<>();
    private final Map<String, Object> modelCache = new ConcurrentHashMap<>();
    private Object defaultModel;

    public Scheduler(Object service, TaskStore taskStore) {
        this.service = service;
        this.taskStore = taskStore;
        this.executor = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "auto-harness-scheduler");
            t.setDaemon(true);
            return t;
        });
    }

    // ── Model resolution ────────────────────────────────────────

    public Object resolveModel(String modelName) {
        if (modelCache.isEmpty()) {
            buildModelCache();
        }
        if (modelName != null && modelCache.containsKey(modelName)) {
            return modelCache.get(modelName);
        }
        return defaultModel;
    }

    private void buildModelCache() {
        // TODO: Wire build_model_from_entry from interface_deep once
        // agent-core-java model-building interface is confirmed (risk decision 9).
        LOG.warn("[Scheduler] buildModelCache stubbed: model-building not yet wired");
    }

    // ── Lifecycle ───────────────────────────────────────────────

    public void start() {
        if (loopFuture != null) {
            LOG.warn("[Scheduler] Already running");
            return;
        }
        loopFuture = executor.scheduleWithFixedDelay(
                this::scheduleLoopTick, 0, POLL_INTERVAL_SECONDS, TimeUnit.SECONDS);
        LOG.info("[Scheduler] Started scheduling loop");
    }

    public void stop() {
        // Cancel running executions
        for (Map.Entry<String, Thread> entry : runningExecutions.entrySet()) {
            entry.getValue().interrupt();
        }
        runningExecutions.clear();

        if (loopFuture != null) {
            loopFuture.cancel(false);
            loopFuture = null;
        }
        executor.shutdown();
        LOG.info("[Scheduler] Stopped");
    }

    // ── Cancel / trigger ─────────────────────────────────────────

    public boolean cancelExecution(String taskId) {
        Thread execThread = runningExecutions.get(taskId);
        if (execThread == null || !execThread.isAlive()) {
            return false;
        }

        Map<String, Object> taskData = taskStore.getTask(taskId);
        String executionId = taskData != null ? String.valueOf(taskData.getOrDefault("current_execution_id", "")) : "";
        String startedAtStr = null;
        String logPathStr = null;

        if (taskData != null) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> history = (List<Map<String, Object>>) (List<?>)
                    taskData.getOrDefault("execution_history", new java.util.ArrayList<>());
            if (history != null) {
                for (int i = history.size() - 1; i >= 0; i--) {
                    Map<String, Object> record = history.get(i);
                    if (executionId.equals(String.valueOf(record.get("execution_id")))) {
                        Object sa = record.get("started_at");
                        startedAtStr = sa != null ? String.valueOf(sa) : null;
                        Object lp = record.get("log_path");
                        logPathStr = lp != null ? String.valueOf(lp) : null;
                        break;
                    }
                }
            }
        }

        // Cancel the service-level run
        if (!executionId.isEmpty()) {
            String sessionId = "sched_" + taskId + "_" + executionId;
            LOG.info("[Scheduler] Cancelling service run for session {}", sessionId);
            cancelServiceSessionRun(sessionId);
        }

        LOG.info("[Scheduler] Cancelling thread for task {}", taskId);
        execThread.interrupt();
        try {
            execThread.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        runningExecutions.remove(taskId);

        if (!executionId.isEmpty() && taskData != null) {
            OffsetDateTime completedAt = Instant.now().atOffset(ZoneOffset.UTC);
            LOG.info("[Scheduler] Recording execution history for cancelled task {}, execution_id {}",
                    taskId, executionId);

            if (logPathStr == null || logPathStr.isEmpty()) {
                Path logPath = taskStore.getLogPath(taskId, executionId);
                logPathStr = String.valueOf(logPath);
            }
            if (startedAtStr == null || startedAtStr.isEmpty()) {
                startedAtStr = completedAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
            }

            Map<String, Object> record = new LinkedHashMap<>();
            record.put("execution_id", executionId);
            record.put("started_at", startedAtStr);
            record.put("completed_at", completedAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
            record.put("status", "cancelled");
            record.put("error", "User cancelled");
            record.put("log_path", logPathStr);
            taskStore.addExecutionRecord(taskId, record);

            Map<String, Object> updates = new LinkedHashMap<>();
            updates.put("status", "cancelled");
            updates.put("current_execution_id", null);
            taskStore.updateTask(taskId, updates);
            LOG.info("[Scheduler] Task {} execution {} marked as cancelled in history",
                    taskId, executionId);
        }

        LOG.info("[Scheduler] Cancelled execution for task: {}", taskId);
        return true;
    }

    public boolean triggerImmediate(String taskId) {
        LOG.info("[Scheduler] trigger_immediate called for task: {}", taskId);
        if (runningExecutions.containsKey(taskId)) {
            LOG.warn("[Scheduler] Task {} already running", taskId);
            return false;
        }
        Map<String, Object> task = taskStore.getTask(taskId);
        if (task == null) {
            LOG.warn("[Scheduler] Task {} not found in task_store", taskId);
            return false;
        }
        if (!"pending".equals(String.valueOf(task.get("status")))) {
            LOG.warn("[Scheduler] Task {} not in pending status: {}", taskId, task.get("status"));
            return false;
        }
        LOG.info("[Scheduler] Spawning execution thread for: {}", taskId);
        Thread execThread = new Thread(() -> executeScheduledTask(task), "auto-harness-exec-" + taskId);
        runningExecutions.put(taskId, execThread);
        execThread.start();
        LOG.info("[Scheduler] Triggered immediate execution for task: {}", taskId);
        return true;
    }

    // ── Scheduling loop ─────────────────────────────────────────

    private void scheduleLoopTick() {
        try {
            List<Map<String, Object>> pendingTasks = taskStore.listPendingTasks();
            for (Map<String, Object> task : pendingTasks) {
                String taskId = String.valueOf(task.get("task_id"));
                if (taskId != null && !taskId.isEmpty() && !runningExecutions.containsKey(taskId)) {
                    Thread execThread = new Thread(() -> executeScheduledTask(task),
                            "auto-harness-exec-" + taskId);
                    runningExecutions.put(taskId, execThread);
                    execThread.start();
                }
            }
        } catch (Exception e) {
            LOG.error("[Scheduler] Loop error", e);
        }
    }

    // ── Task execution ──────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private void executeScheduledTask(Map<String, Object> task) {
        String taskId = String.valueOf(task.get("task_id"));
        String query = String.valueOf(task.get("query"));
        int intervalHours = toInt(task.get("interval_hours"), 4);
        String modelName = task.get("model_name") != null ? String.valueOf(task.get("model_name")) : null;
        String pipeline = task.get("pipeline") != null ? String.valueOf(task.get("pipeline")) : null;

        if (taskId.isEmpty() || "null".equals(taskId) || query.isEmpty() || "null".equals(query)) {
            LOG.warn("[Scheduler] Invalid task data: {}", task);
            return;
        }

        String executionId = "exec_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String sessionId = "sched_" + taskId + "_" + executionId;

        Map<String, Object> runningUpdate = new LinkedHashMap<>();
        runningUpdate.put("status", "running");
        runningUpdate.put("current_execution_id", executionId);
        taskStore.updateTask(taskId, runningUpdate);

        OffsetDateTime startedAt = Instant.now().atOffset(ZoneOffset.UTC);
        Path logPath = taskStore.getLogPath(taskId, executionId);
        String finalStatus = "success";
        String errorMsg = "";

        try {
            LOG.info("[Scheduler] Using agent from service for task {}: agent_set={}",
                    taskId, isAgentSetOnService());

            // TODO: Wire AgentRequest construction + service.run() streaming
            // once agent-core-java streaming pipeline interface is confirmed
            // (risk decision 9). The Python builds an AgentRequest and streams
            // chunks from service.run(), appending each to the log file.
            String pipelinePreference = pipeline != null ? pipeline : "meta_evolve";
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("mode", "auto_harness");
            params.put("scheduled", true);
            params.put("pipeline_preference", pipelinePreference);
            Object optTask = task.get("optimization_task");
            if (optTask instanceof Map<?, ?>) {
                params.put("optimization_task", optTask);
            }
            String repoUrl = String.valueOf(task.getOrDefault("repo_url", ""));
            if (!repoUrl.isEmpty() && !"null".equals(repoUrl)) {
                params.put("repo_url", repoUrl);
            }

            Object model = resolveModel(modelName);
            LOG.info("[Scheduler] Resolved model for task {}: has_model={} (requested={})",
                    taskId, model != null, modelName);

            // Stub: log that execution would happen here
            Map<String, Object> logChunk = new LinkedHashMap<>();
            logChunk.put("event_type", "harness.session_finished");
            logChunk.put("is_terminal", true);
            logChunk.put("content", "[Scheduler stubbed: service.run() not yet wired]");
            appendLog(logPath, Json.stringify(logChunk) + "\n");

            LOG.info("[Scheduler] Task {} execution {} completed (stubbed)", taskId, executionId);

        } catch (Exception e) {
            if (Thread.currentThread().isInterrupted()) {
                finalStatus = "cancelled";
                LOG.info("[Scheduler] Task {} execution {} cancelled", taskId, executionId);
            } else {
                finalStatus = "failed";
                errorMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                LOG.error("[Scheduler] Task {} execution {} failed: {}", taskId, executionId, e.getMessage(), e);
            }
        } finally {
            try {
                if ("success".equals(finalStatus) && Files.isRegularFile(logPath)
                        && !RunLogStatus.hasTerminalSessionEvent(logPath)) {
                    LOG.warn("[Scheduler] Task {} execution {} ended without terminal session event",
                            taskId, executionId);
                }
                if ("success".equals(finalStatus) && Files.isRegularFile(logPath)) {
                    Map<String, Object> result = taskStore.determinePipelineStatusFromLog(logPath);
                    if (Boolean.TRUE.equals(result.get("failed"))) {
                        finalStatus = "failed";
                        errorMsg = String.valueOf(result.getOrDefault("error", ""));
                    }
                }

                OffsetDateTime completedAt = Instant.now().atOffset(ZoneOffset.UTC);
                Map<String, Object> record = new LinkedHashMap<>();
                record.put("execution_id", executionId);
                record.put("started_at", startedAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
                record.put("completed_at", completedAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
                record.put("status", finalStatus);
                record.put("error", errorMsg);
                record.put("log_path", String.valueOf(logPath));
                taskStore.addExecutionRecord(taskId, record);

                if (!"cancelled".equals(finalStatus)) {
                    boolean isOneTime = toBool(task.get("is_one_time"), false);
                    if (isOneTime) {
                        Map<String, Object> updates = new LinkedHashMap<>();
                        updates.put("status", finalStatus);
                        updates.put("current_execution_id", null);
                        taskStore.updateTask(taskId, updates);
                        LOG.info("[Scheduler] One-time task {} finished with status: {}", taskId, finalStatus);
                    } else {
                        OffsetDateTime nextRun = completedAt.plusHours(intervalHours);
                        Map<String, Object> updates = new LinkedHashMap<>();
                        updates.put("status", "pending");
                        updates.put("current_execution_id", null);
                        updates.put("next_run_time", nextRun.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
                        taskStore.updateTask(taskId, updates);
                    }
                } else {
                    Map<String, Object> updates = new LinkedHashMap<>();
                    updates.put("status", "cancelled");
                    updates.put("current_execution_id", null);
                    taskStore.updateTask(taskId, updates);
                }
            } catch (Exception finallyErr) {
                LOG.error("[Scheduler] finally block error for task {}", taskId, finallyErr);
            }
            runningExecutions.remove(taskId);
        }
    }

    // ── Helpers ──────────────────────────────────────────────────

    private void appendLog(Path logPath, String line) {
        try {
            Files.createDirectories(logPath.getParent());
            Files.writeString(logPath, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            LOG.warn("[Scheduler] Failed to append log: {}", e.getMessage());
        }
    }

    private boolean isAgentSetOnService() {
        // TODO: Wire service._agent reflection once service interface is confirmed
        return false;
    }

    private void cancelServiceSessionRun(String sessionId) {
        // TODO: Wire service.cancel_session_run(sessionId) once service
        // interface is confirmed (risk decision 9).
        LOG.debug("[Scheduler] cancelServiceSessionRun stubbed for session {}", sessionId);
    }

    private static int toInt(Object v, int def) {
        if (v == null) {
            return def;
        }
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static boolean toBool(Object v, boolean def) {
        if (v == null) {
            return def;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        return Boolean.parseBoolean(String.valueOf(v));
    }
}
