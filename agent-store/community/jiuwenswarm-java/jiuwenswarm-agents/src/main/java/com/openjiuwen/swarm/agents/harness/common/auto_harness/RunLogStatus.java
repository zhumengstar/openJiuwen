/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.auto_harness;

import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Structured run-log status helpers for scheduled auto-harness tasks.
 *
 * <p>Mirrors Python {@code jiuwenswarm/agents/harness/common/auto_harness/run_log_status.py}.
 * These are pure, synchronous helpers that parse JSON-Lines run logs and summarize stage progress.
 *
 * @since 0.2.5
 */
public final class RunLogStatus {

    private static final Logger LOG = LoggerFactory.getLogger(RunLogStatus.class);

    /** Canonical meta-evolve stage order. */
    public static final List<String> META_EVOLVE_STAGE_ORDER = List.of(
            "assess", "plan", "implement", "verify", "commit", "publish", "learnings");

    /** Human-readable display names keyed by stage slot. */
    public static final Map<String, String> STAGE_DISPLAY_NAMES = mapOf(
            "assess", "评估",
            "plan", "规划",
            "implement", "实现",
            "verify", "验证",
            "commit", "提交",
            "publish", "发布 PR",
            "learnings", "经验总结",
            "build_verify", "构建验证",
            "activate", "激活");

    /** Terminal task statuses — terminal tasks do not need log reads for live status. */
    public static final java.util.Set<String> TERMINAL_STATUSES = java.util.Set.of(
            "success", "failed", "cancelled", "pr_created",
            "completed", "completed_without_pr", "skipped", "needs_human");

    /** Key event types — only these events are read when reverse-reading a live log. */
    public static final java.util.Set<String> KEY_EVENT_TYPES = java.util.Set.of(
            "harness.stage_result", "harness.session_finished");

    private RunLogStatus() {
    }

    /** Functional interface mirroring Python {@code SkippedStageInferer}. */
    @FunctionalInterface
    public interface SkippedStageInferer {
        List<String> infer(String content);
    }

    /** Functional interface mirroring Python {@code ProgressEnricher}. */
    @FunctionalInterface
    public interface ProgressEnricher {
        Map<String, Object> enrich(Map<String, Object> progress, List<Map<String, Object>> logs);
    }

    /** Infer skipped stages with optional scenario-specific extensions. */
    public static List<String> inferSkippedStagesFromMessage(
            String content, List<SkippedStageInferer> inferers) {
        List<String> skipped = new ArrayList<>();
        if (inferers == null) {
            return skipped;
        }
        for (SkippedStageInferer inferer : inferers) {
            for (String stage : inferer.infer(content)) {
                if (!skipped.contains(stage)) {
                    skipped.add(stage);
                }
            }
        }
        return skipped;
    }

    /** Return a stable failure code suitable for compact UI display. */
    public static String classifyFailure(String error, String lastMessage) {
        String text = (strOrEmpty(error) + "\n" + strOrEmpty(lastMessage)).toLowerCase();
        if (text.contains("no allowed files")
                || text.contains("no changes")
                || text.contains("did not create a new commit")) {
            return "no_effective_diff";
        }
        if (text.contains("git branch push failed") || text.contains("push failed")) {
            return "push_rejected";
        }
        List<String> verifyKeywords = Arrays.asList("lint", "type-check", "ci", "verify");
        for (String k : verifyKeywords) {
            if (text.contains(k)) {
                return "verify_failed";
            }
        }
        if (text.contains("file must be read before editing") || text.contains("tool")) {
            return "agent_tool_error";
        }
        return "unknown_failure";
    }

    /** Resolve the latest existing run log for a scheduled task record. */
    @SuppressWarnings("unchecked")
    public static Path resolveLatestTaskLogPath(Map<String, Object> task, Path runsDir) {
        String taskId = strOrEmpty(task.get("task_id"));
        String currentExecutionId = strOrEmpty(task.get("current_execution_id"));
        if (!taskId.isEmpty() && !currentExecutionId.isEmpty()) {
            Path current = runsDir.resolve(taskId).resolve(currentExecutionId).resolve("log.json");
            if (Files.exists(current)) {
                return current;
            }
        }

        Object historyRaw = task.get("execution_history");
        List<Map<String, Object>> history = historyRaw instanceof List<?> l
                ? (List<Map<String, Object>>) (List<?>) l : List.of();
        List<Map<String, Object>> sorted = new ArrayList<>(history);
        sorted.sort((a, b) -> {
            String ka = strOrEmpty(a.get("completed_at"));
            if (ka.isEmpty()) {
                ka = strOrEmpty(a.get("started_at"));
            }
            String kb = strOrEmpty(b.get("completed_at"));
            if (kb.isEmpty()) {
                kb = strOrEmpty(b.get("started_at"));
            }
            return kb.compareTo(ka); // reverse
        });
        for (Map<String, Object> record : sorted) {
            List<Path> candidates = new ArrayList<>();
            String logPathStr = strOrEmpty(record.get("log_path"));
            if (!logPathStr.isEmpty()) {
                candidates.add(Path.of(logPathStr));
            }
            String executionId = strOrEmpty(record.get("execution_id"));
            if (!taskId.isEmpty() && !executionId.isEmpty()) {
                candidates.add(runsDir.resolve(taskId).resolve(executionId).resolve("log.json"));
            }
            for (Path candidate : candidates) {
                if (Files.exists(candidate)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    /** Format a one-line progress summary suitable for UI display. */
    @SuppressWarnings("unchecked")
    public static String formatProgressSummary(Map<String, Object> progress) {
        String failedStage = strOrEmpty(progress.get("failed_stage"));
        String currentStage = strOrEmpty(progress.get("current_stage"));
        Object completedRaw = progress.get("completed_stages");
        List<String> completed = completedRaw instanceof List<?> c
                ? (List<String>) (List<?>) c : List.of();
        Object stagesRaw = progress.get("stages");
        int total = stagesRaw instanceof List<?> s ? s.size() : 0;
        if (!failedStage.isEmpty()) {
            return "失败于 " + STAGE_DISPLAY_NAMES.getOrDefault(failedStage, failedStage);
        }
        if (!currentStage.isEmpty()) {
            String name = STAGE_DISPLAY_NAMES.getOrDefault(currentStage, currentStage);
            return completed.size() + "/" + total + " 已完成，正在 " + name;
        }
        if (total != 0 && completed.size() >= total) {
            return completed.size() + "/" + total + " 已完成";
        }
        if (total != 0) {
            return completed.size() + "/" + total + " 已完成";
        }
        return "暂无阶段日志";
    }

    /** Summarize stage progress from structured harness logs. */
    public static Map<String, Object> summarizeProgressFromLogs(
            List<Map<String, Object>> logs,
            List<SkippedStageInferer> skippedStageInferers,
            List<ProgressEnricher> progressEnrichers) {
        String pipeline = "";
        List<String> stageOrder = new ArrayList<>();
        Map<String, String> stageStatus = new LinkedHashMap<>();
        Map<String, List<String>> stageMessages = new LinkedHashMap<>();
        String lastStageMessage = "";
        String lastMessageStage = "";
        String lastEventType = "";
        String lastError = "";

        for (Map<String, Object> entry : logs) {
            String eventType = strOrEmpty(entry.get("event_type"));
            if (!eventType.isEmpty()) {
                lastEventType = eventType;
            }
            if ("harness.message".equals(eventType)) {
                if (entry.get("pipeline") != null && entry.get("stages") != null) {
                    pipeline = strOrEmpty(entry.get("pipeline"));
                    if (pipeline.isEmpty()) {
                        pipeline = pipeline;
                    }
                    Object stagesRaw = entry.get("stages");
                    stageOrder.clear();
                    if (stagesRaw instanceof List<?> stages) {
                        for (Object s : stages) {
                            if (s instanceof Map<?, ?> stage) {
                                String slot = strOrEmpty(stage.get("slot"));
                                if (!slot.isEmpty()) {
                                    stageOrder.add(slot);
                                }
                            }
                        }
                    }
                }
                String stage = strOrEmpty(entry.get("stage"));
                String content = strOrEmpty(entry.get("content"));
                for (String skippedStage : inferSkippedStagesFromMessage(content, skippedStageInferers)) {
                    stageStatus.putIfAbsent(skippedStage, "skipped");
                    if (!stageOrder.contains(skippedStage)) {
                        stageOrder.add(skippedStage);
                    }
                }
                if (!stage.isEmpty()) {
                    lastMessageStage = stage;
                    if (!content.isEmpty()) {
                        lastStageMessage = content;
                        stageMessages.computeIfAbsent(stage, k -> new ArrayList<>()).add(content);
                    }
                }
            } else if ("harness.stage_result".equals(eventType) && entry.get("scope") == null) {
                String stage = strOrEmpty(entry.get("stage"));
                String status = strOrEmpty(entry.get("status"));
                if (!stage.isEmpty()) {
                    stageStatus.put(stage, status);
                    if (entry.get("error") != null) {
                        lastError = strOrEmpty(entry.get("error"));
                    }
                    if (!stageOrder.contains(stage)) {
                        stageOrder.add(stage);
                    }
                    Object messages = entry.get("messages");
                    if (messages instanceof List<?> msgs) {
                        List<String> bucket = stageMessages.computeIfAbsent(stage, k -> new ArrayList<>());
                        for (Object m : msgs) {
                            bucket.add(String.valueOf(m));
                        }
                    }
                }
            } else if ("harness.session_finished".equals(eventType) && entry.get("error") != null) {
                lastError = strOrEmpty(entry.get("error"));
            }
        }

        if (stageOrder.isEmpty()) {
            stageOrder = new ArrayList<>(META_EVOLVE_STAGE_ORDER);
            for (String stage : stageStatus.keySet()) {
                if (!stageOrder.contains(stage)) {
                    stageOrder.add(stage);
                }
            }
        }

        List<String> completed = new ArrayList<>();
        for (String stage : stageOrder) {
            String status = stageStatus.get(stage);
            if ("success".equals(status) || "skipped".equals(status)) {
                completed.add(stage);
            }
        }
        String failedStage = "";
        for (String stage : stageOrder) {
            if ("failed".equals(stageStatus.get(stage))) {
                failedStage = stage;
                break;
            }
        }
        String currentStage = "";
        if (failedStage.isEmpty()) {
            if (!lastMessageStage.isEmpty()
                    && !java.util.Set.of("success", "failed", "skipped").contains(stageStatus.get(lastMessageStage))) {
                currentStage = lastMessageStage;
            } else {
                for (String stage : stageOrder) {
                    String status = stageStatus.get(stage);
                    if (!"success".equals(status) && !"skipped".equals(status)) {
                        currentStage = stage;
                        break;
                    }
                }
            }
        }

        List<Map<String, Object>> stages = new ArrayList<>();
        for (String stage : stageOrder) {
            String status = stageStatus.get(stage);
            if (status == null) {
                status = stage.equals(currentStage) ? "running" : "pending";
            }
            List<String> recentMessages = stageMessages.getOrDefault(stage, List.of());
            List<String> tail = recentMessages.subList(
                    Math.max(0, recentMessages.size() - 3), recentMessages.size());
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("stage", stage);
            entry.put("name", STAGE_DISPLAY_NAMES.getOrDefault(stage, stage));
            entry.put("status", status);
            entry.put("messages", tail);
            stages.add(entry);
        }

        Map<String, Object> progress = new LinkedHashMap<>();
        progress.put("pipeline", pipeline);
        progress.put("stages", stages);
        progress.put("completed_stages", completed);
        progress.put("current_stage", currentStage);
        progress.put("failed_stage", failedStage);
        progress.put("last_message", lastStageMessage);
        progress.put("last_event_type", lastEventType);
        progress.put("last_error", lastError);
        progress.put("failure_code", !failedStage.isEmpty()
                ? classifyFailure(lastError, lastStageMessage) : "");
        if (progressEnrichers != null) {
            for (ProgressEnricher enricher : progressEnrichers) {
                progress = enricher.enrich(progress, logs);
            }
        }
        progress.put("summary", formatProgressSummary(progress));
        return progress;
    }

    /** Parse a JSON Lines log file and determine whether the pipeline succeeded. */
    public static Map<String, Object> determinePipelineStatusFromLog(
            Path logPath, List<SkippedStageInferer> skippedStageInferers) {
        String pipelineType = "";
        List<String> pipelineStages = new ArrayList<>();
        Map<String, String> stageResults = new LinkedHashMap<>();

        try {
            for (String line : Files.readAllLines(logPath, StandardCharsets.UTF_8)) {
                String trimmed = line.strip();
                if (trimmed.isEmpty()) {
                    continue;
                }
                Map<String, Object> entry;
                try {
                    entry = Json.parseMap(trimmed);
                } catch (Exception e) {
                    continue;
                }
                if ("harness.message".equals(strOrEmpty(entry.get("event_type")))
                        && entry.get("stages") != null && entry.get("pipeline") != null) {
                    pipelineStages.clear();
                    if (entry.get("stages") instanceof List<?> stages) {
                        for (Object s : stages) {
                            if (s instanceof Map<?, ?> m) {
                                pipelineStages.add(strOrEmpty(m.get("slot")));
                            }
                        }
                    }
                    pipelineType = strOrEmpty(entry.get("pipeline"));
                }
                if ("harness.message".equals(strOrEmpty(entry.get("event_type")))) {
                    String content = strOrEmpty(entry.get("content"));
                    for (String skippedStage : inferSkippedStagesFromMessage(content, skippedStageInferers)) {
                        stageResults.putIfAbsent(skippedStage, "skipped");
                    }
                }
                if ("harness.stage_result".equals(strOrEmpty(entry.get("event_type")))
                        && entry.get("scope") == null) {
                    String slot = strOrEmpty(entry.get("stage"));
                    String status = strOrEmpty(entry.get("status"));
                    if (!slot.isEmpty()) {
                        stageResults.put(slot, status);
                    }
                }
            }
        } catch (Exception exc) {
            LOG.warn("[AutoHarnessRunLogStatus] Failed to read log {}: {}", logPath, exc.getMessage());
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("failed", false);
            r.put("error", "");
            return r;
        }

        if ("extended_evolve_pipeline".equals(pipelineType)) {
            if (!stageResults.containsKey("build_verify")) {
                return mapOf("failed", true, "error", "Stage 'build_verify' not appeared");
            }
            String activateStatus = stageResults.get("activate");
            if (!"success".equals(activateStatus) && !"skipped".equals(activateStatus)) {
                return mapOf("failed", true, "error",
                        "Stage 'activate' " + (activateStatus == null ? "not completed" : activateStatus));
            }
            return mapOf("failed", false, "error", "");
        }

        for (String slot : pipelineStages) {
            String result = stageResults.get(slot);
            if (!"success".equals(result) && !"skipped".equals(result)) {
                return mapOf("failed", true, "error",
                        "Stage '" + slot + "' " + (result == null ? "not completed" : result));
            }
        }
        return mapOf("failed", false, "error", "");
    }

    /** Return whether a structured run log contains a terminal session event. */
    public static boolean hasTerminalSessionEvent(Path logPath) {
        try {
            for (String line : Files.readAllLines(logPath, StandardCharsets.UTF_8)) {
                String trimmed = line.strip();
                if (trimmed.isEmpty()) {
                    continue;
                }
                Map<String, Object> entry;
                try {
                    entry = Json.parseMap(trimmed);
                } catch (Exception e) {
                    continue;
                }
                if ("harness.session_finished".equals(strOrEmpty(entry.get("event_type")))
                        && Boolean.TRUE.equals(entry.get("is_terminal"))) {
                    return true;
                }
            }
        } catch (Exception exc) {
            LOG.warn("[AutoHarnessRunLogStatus] Failed to scan terminal event in {}: {}", logPath, exc.getMessage());
        }
        return false;
    }

    /** Reverse-read a log file, collecting only key events (stage_result, session_finished). */
    public static List<Map<String, Object>> readKeyEventsReverse(Path logPath, int maxEvents) {
        List<Map<String, Object>> events = new ArrayList<>();
        try {
            long fileSize = Files.size(logPath);
            int chunkSize = 4096;
            StringBuilder buffer = new StringBuilder();
            long pos = fileSize;

            while (pos > 0 && events.size() < maxEvents) {
                int readSize = (int) Math.min(chunkSize, pos);
                pos -= readSize;
                byte[] bytes = new byte[readSize];
                try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(logPath,
                        java.nio.file.StandardOpenOption.READ)) {
                    ch.position(pos);
                    java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(bytes);
                    ch.read(bb);
                }
                buffer.insert(0, new String(bytes, StandardCharsets.UTF_8));

                String bufStr = buffer.toString();
                int lastNewline = bufStr.lastIndexOf('\n');
                if (lastNewline == -1) {
                    buffer = new StringBuilder(bufStr);
                    continue;
                }
                String tail = bufStr.substring(lastNewline + 1);
                String linesStr = bufStr.substring(0, lastNewline + 1);
                buffer = new StringBuilder(tail);

                String[] lines = linesStr.split("\n");
                for (int i = lines.length - 1; i >= 0; i--) {
                    String line = lines[i].strip();
                    if (line.isEmpty()) {
                        continue;
                    }
                    try {
                        Map<String, Object> entry = Json.parseMap(line);
                        if (KEY_EVENT_TYPES.contains(strOrEmpty(entry.get("event_type")))) {
                            events.add(entry);
                        }
                    } catch (Exception e) {
                        // skip
                    }
                }
            }
        } catch (Exception exc) {
            LOG.warn("[AutoHarnessRunLogStatus] Failed to reverse read {}: {}", logPath, exc.getMessage());
        }
        return events;
    }

    /** Build a progress summary from reverse-read key events. */
    public static Map<String, Object> summarizeProgressFromKeyEvents(List<Map<String, Object>> keyEvents) {
        Map<String, String> stageStatus = new LinkedHashMap<>();
        Map<String, List<String>> stageMessages = new LinkedHashMap<>();
        String lastError = "";
        String failedStage = "";

        // key events were reverse-collected; iterate forward
        List<Map<String, Object>> forward = new ArrayList<>(keyEvents);
        Collections.reverse(forward);
        for (Map<String, Object> entry : forward) {
            String eventType = strOrEmpty(entry.get("event_type"));
            if ("harness.stage_result".equals(eventType) && entry.get("scope") == null) {
                String stage = strOrEmpty(entry.get("stage"));
                String status = strOrEmpty(entry.get("status"));
                if (!stage.isEmpty()) {
                    stageStatus.put(stage, status);
                    if (entry.get("error") != null) {
                        lastError = strOrEmpty(entry.get("error"));
                    }
                    Object messages = entry.get("messages");
                    if (messages instanceof List<?> msgs) {
                        List<String> bucket = stageMessages.computeIfAbsent(stage, k -> new ArrayList<>());
                        for (Object m : msgs) {
                            bucket.add(String.valueOf(m));
                        }
                    }
                }
            } else if ("harness.session_finished".equals(eventType)) {
                if (entry.get("error") != null) {
                    lastError = strOrEmpty(entry.get("error"));
                }
            }
        }

        for (String stage : META_EVOLVE_STAGE_ORDER) {
            if ("failed".equals(stageStatus.get(stage))) {
                failedStage = stage;
                break;
            }
        }

        String currentStage = "";
        if (failedStage.isEmpty()) {
            for (String stage : META_EVOLVE_STAGE_ORDER) {
                String status = stageStatus.get(stage);
                if (!"success".equals(status) && !"skipped".equals(status) && !"failed".equals(status)) {
                    if ("running".equals(status)) {
                        currentStage = stage;
                    } else if (status == null && !currentStage.isEmpty()) {
                        break;
                    }
                }
            }
        }

        List<String> completed = new ArrayList<>();
        for (String stage : META_EVOLVE_STAGE_ORDER) {
            String status = stageStatus.get(stage);
            if ("success".equals(status) || "skipped".equals(status)) {
                completed.add(stage);
            }
        }

        List<Map<String, Object>> stages = new ArrayList<>();
        for (String stage : META_EVOLVE_STAGE_ORDER) {
            String status = stageStatus.get(stage);
            if (status == null) {
                status = stage.equals(currentStage) ? "running" : "pending";
            }
            List<String> msgs = stageMessages.getOrDefault(stage, List.of());
            List<String> tail = msgs.subList(Math.max(0, msgs.size() - 3), msgs.size());
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("stage", stage);
            entry.put("name", STAGE_DISPLAY_NAMES.getOrDefault(stage, stage));
            entry.put("status", status);
            entry.put("messages", tail);
            stages.add(entry);
        }

        Map<String, Object> progress = new LinkedHashMap<>();
        progress.put("stages", stages);
        progress.put("completed_stages", completed);
        progress.put("current_stage", currentStage);
        progress.put("failed_stage", failedStage);
        progress.put("last_error", lastError);
        progress.put("failure_code", !failedStage.isEmpty() ? classifyFailure(lastError, "") : "");
        Map<String, Object> summaryInput = new LinkedHashMap<>();
        summaryInput.put("stages", stages);
        summaryInput.put("completed_stages", completed);
        summaryInput.put("current_stage", currentStage);
        summaryInput.put("failed_stage", failedStage);
        progress.put("summary", formatProgressSummary(summaryInput));
        return progress;
    }

    // --- small helpers ---

    static String strOrEmpty(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    @SafeVarargs
    static <K, V> Map<K, V> mapOf(Object... kv) {
        Map<K, V> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            @SuppressWarnings("unchecked")
            K k = (K) kv[i];
            @SuppressWarnings("unchecked")
            V v = (V) kv[i + 1];
            m.put(k, v);
        }
        return m;
    }

    private static final java.util.Set<String> SUCCESS_OR_SKIPPED = java.util.Set.of("success", "skipped");
    @SuppressWarnings("unused")
    private static java.util.Set<String> successOrSkipped() {
        return SUCCESS_OR_SKIPPED;
    }

    @SuppressWarnings("unused")
    private static Map<String, Object> emptyProgressStages() {
        List<Map<String, Object>> stages = new ArrayList<>();
        for (String stage : META_EVOLVE_STAGE_ORDER) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("stage", stage);
            e.put("name", STAGE_DISPLAY_NAMES.getOrDefault(stage, stage));
            e.put("status", "pending");
            e.put("messages", new ArrayList<>());
            stages.add(e);
        }
        return mapOf("stages", stages, "completed_stages", new ArrayList<>(),
                "current_stage", "", "failed_stage", "");
    }
}
