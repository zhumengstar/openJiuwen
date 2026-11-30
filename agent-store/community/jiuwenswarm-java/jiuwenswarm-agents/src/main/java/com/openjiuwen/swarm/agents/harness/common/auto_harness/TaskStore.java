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
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Task metadata storage for scheduled auto-harness tasks.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.auto_harness.task_store}.
 *
 * <p>Storage layout:
 * <pre>
 * ~/.jiuwenswarm-java/auto-harness/
 * ├── scheduled-tasks.json        # Task index
 * └── runs/
 *     └── sch_abc123/
 *         ├── exec_001/
 *         │   └── log.json        # Structured log (JSON Lines)
 *         └── latest -&gt; exec_001  # Symlink to latest
 * </pre>
 *
 * <p>Uses in-memory cache for reads to avoid blocking I/O. Writes persist
 * to disk under a lock.
 */
public final class TaskStore {

    private static final Logger LOG = LoggerFactory.getLogger(TaskStore.class);

    private final Path dataDir;
    private final Path tasksFile;
    private final Path runsDir;
    private Map<String, Object> tasksCache;
    private final ReentrantLock saveLock = new ReentrantLock();
    private final List<RunLogStatus.SkippedStageInferer> skippedStageInferers = new ArrayList<>();
    private final List<RunLogStatus.ProgressEnricher> progressEnrichers = new ArrayList<>();

    public TaskStore(Path dataDir) {
        this.dataDir = dataDir;
        this.tasksFile = dataDir.resolve("scheduled-tasks.json");
        this.runsDir = dataDir.resolve("runs");
        this.tasksCache = null;
        ensureDirs();
    }

    private void ensureDirs() {
        try {
            Files.createDirectories(runsDir);
        } catch (IOException e) {
            LOG.warn("[TaskStore] Failed to create runs dir: {}", e.getMessage());
        }
    }

    // ── Load / save ──────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private Map<String, Object> loadTasks() {
        if (tasksCache != null) {
            return tasksCache;
        }
        if (!Files.isRegularFile(tasksFile)) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tasks", new ArrayList<>());
            result.put("last_updated", null);
            tasksCache = result;
            return result;
        }
        try {
            String text = Files.readString(tasksFile, StandardCharsets.UTF_8);
            Map<String, Object> data = Json.parseMap(text);
            if (data == null) {
                data = new LinkedHashMap<>();
                data.put("tasks", new ArrayList<>());
                data.put("last_updated", null);
            }
            tasksCache = data;
            return data;
        } catch (Exception e) {
            LOG.warn("[TaskStore] Failed to load tasks file: {}", e.getMessage());
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("tasks", new ArrayList<>());
            result.put("last_updated", null);
            tasksCache = result;
            return result;
        }
    }

    private void saveTasks(Map<String, Object> data) {
        data.put("last_updated", Instant.now().atOffset(ZoneOffset.UTC)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        tasksCache = data;
        String jsonStr = Json.stringifyPretty(data);
        saveLock.lock();
        try {
            Files.createDirectories(tasksFile.getParent());
            Files.writeString(tasksFile, jsonStr, StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOG.warn("[TaskStore] Failed to write tasks file: {}", e.getMessage());
        } finally {
            saveLock.unlock();
        }
    }

    // ── Task CRUD ────────────────────────────────────────────────

    public void addTask(Map<String, Object> task) {
        Map<String, Object> data = loadTasks();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tasks = (List<Map<String, Object>>) (List<?>) data.get("tasks");
        if (tasks == null) {
            tasks = new ArrayList<>();
            data.put("tasks", tasks);
        }
        tasks.add(task);
        saveTasks(data);
        LOG.info("[TaskStore] Added task: {}", task.get("task_id"));
    }

    @SuppressWarnings("unchecked")
    public void updateTask(String taskId, Map<String, Object> updates) {
        Map<String, Object> data = loadTasks();
        List<Map<String, Object>> tasks = (List<Map<String, Object>>) (List<?>) data.get("tasks");
        if (tasks == null) {
            return;
        }
        for (Map<String, Object> task : tasks) {
            if (taskId.equals(String.valueOf(task.get("task_id")))) {
                task.putAll(updates);
                break;
            }
        }
        saveTasks(data);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> getTask(String taskId) {
        Map<String, Object> data = loadTasks();
        List<Map<String, Object>> tasks = (List<Map<String, Object>>) (List<?>) data.get("tasks");
        if (tasks == null) {
            return null;
        }
        for (Map<String, Object> task : tasks) {
            if (taskId.equals(String.valueOf(task.get("task_id")))) {
                return task;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> listTasks() {
        Map<String, Object> data = loadTasks();
        Object tasksObj = data.get("tasks");
        if (tasksObj instanceof List<?> l) {
            return (List<Map<String, Object>>) (List<?>) l;
        }
        return new ArrayList<>();
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> listPendingTasks() {
        Map<String, Object> data = loadTasks();
        List<Map<String, Object>> tasks = (List<Map<String, Object>>) (List<?>) data.get("tasks");
        if (tasks == null) {
            return new ArrayList<>();
        }
        OffsetDateTime now = Instant.now().atOffset(ZoneOffset.UTC);
        List<Map<String, Object>> pending = new ArrayList<>();
        for (Map<String, Object> task : tasks) {
            if (!"pending".equals(String.valueOf(task.get("status")))) {
                continue;
            }
            Object nextRunObj = task.get("next_run_time");
            if (nextRunObj == null) {
                continue;
            }
            try {
                OffsetDateTime nextRun = OffsetDateTime.parse(String.valueOf(nextRunObj));
                if (!now.isBefore(nextRun)) {
                    pending.add(task);
                }
            } catch (Exception e) {
                LOG.warn("[TaskStore] Invalid next_run_time format for task {}: {}",
                        task.get("task_id"), nextRunObj);
            }
        }
        return pending;
    }

    @SuppressWarnings("unchecked")
    public boolean deleteTask(String taskId) {
        Map<String, Object> data = loadTasks();
        List<Map<String, Object>> tasks = (List<Map<String, Object>>) (List<?>) data.get("tasks");
        if (tasks == null) {
            return false;
        }
        boolean taskFound = false;
        List<Map<String, Object>> newTasks = new ArrayList<>();
        for (Map<String, Object> task : tasks) {
            if (taskId.equals(String.valueOf(task.get("task_id")))) {
                taskFound = true;
            } else {
                newTasks.add(task);
            }
        }
        if (!taskFound) {
            return false;
        }
        data.put("tasks", newTasks);
        saveTasks(data);

        // Remove log directory
        Path runDir = runsDir.resolve(taskId);
        if (Files.isDirectory(runDir)) {
            try {
                deleteRecursively(runDir);
                LOG.info("[TaskStore] Removed log directory for task: {}", taskId);
            } catch (IOException e) {
                LOG.warn("[TaskStore] Failed to remove log directory: {}", e.getMessage());
            }
        }
        LOG.info("[TaskStore] Deleted task: {}", taskId);
        return true;
    }

    @SuppressWarnings("unchecked")
    public void addExecutionRecord(String taskId, Map<String, Object> record) {
        Map<String, Object> data = loadTasks();
        List<Map<String, Object>> tasks = (List<Map<String, Object>>) (List<?>) data.get("tasks");
        if (tasks == null) {
            return;
        }
        for (Map<String, Object> task : tasks) {
            if (taskId.equals(String.valueOf(task.get("task_id")))) {
                Object histObj = task.get("execution_history");
                List<Map<String, Object>> history;
                if (histObj instanceof List<?> l) {
                    history = (List<Map<String, Object>>) (List<?>) l;
                } else {
                    history = new ArrayList<>();
                }
                history.add(record);
                task.put("execution_history", history);
                break;
            }
        }
        saveTasks(data);
    }

    // ── Log paths ────────────────────────────────────────────────

    public Path getLogPath(String taskId, String executionId) {
        Path runDir = runsDir.resolve(taskId).resolve(executionId);
        try {
            Files.createDirectories(runDir);
        } catch (IOException e) {
            LOG.warn("[TaskStore] Failed to create run dir: {}", e.getMessage());
        }
        return runDir.resolve("log.json");
    }

    // ── Log read/write ───────────────────────────────────────────

    public static void writeLog(Path path, List<Map<String, Object>> chunks) {
        try {
            Files.createDirectories(path.getParent());
            StringBuilder sb = new StringBuilder();
            for (Map<String, Object> chunk : chunks) {
                sb.append(Json.stringify(chunk)).append("\n");
            }
            Files.writeString(path, sb.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOG.warn("[TaskStore] Failed to write log: {}", e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> readLog(Path path, int offset, int limit) {
        if (!Files.isRegularFile(path)) {
            return new ArrayList<>();
        }
        try {
            List<Map<String, Object>> logs = new ArrayList<>();
            int validCount = 0;
            boolean readAll = limit <= 0;
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                line = line.strip();
                if (line.isEmpty()) {
                    continue;
                }
                try {
                    Map<String, Object> entry = Json.parseMap(line);
                    if (entry == null) {
                        continue;
                    }
                    validCount++;
                    if (validCount <= offset) {
                        continue;
                    }
                    if (readAll || logs.size() < limit) {
                        logs.add(entry);
                    } else {
                        break;
                    }
                } catch (Exception ignore) {
                    // skip invalid JSON lines
                }
            }
            return logs;
        } catch (Exception e) {
            LOG.warn("[TaskStore] Failed to read log as JSON Lines: {}, trying legacy format",
                    e.getMessage());
        }

        // Legacy array format fallback
        try {
            String content = Files.readString(path, StandardCharsets.UTF_8).strip();
            if (content.isEmpty()) {
                return new ArrayList<>();
            }
            List<Map<String, Object>> logs = Json.parseList(content);
            if (logs != null) {
                int from = Math.min(offset, logs.size());
                int to = limit <= 0 ? logs.size() : Math.min(offset + limit, logs.size());
                return new ArrayList<>(logs.subList(from, to));
            }
        } catch (Exception ignore) {
            // fallthrough
        }
        return new ArrayList<>();
    }

    public static int getLogLineCount(Path path) {
        if (!Files.isRegularFile(path)) {
            return 0;
        }
        try {
            int count = 0;
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                line = line.strip();
                if (line.isEmpty()) {
                    continue;
                }
                try {
                    Json.parseMap(line);
                    count++;
                } catch (Exception ignore) {
                    // skip invalid lines
                }
            }
            return count;
        } catch (Exception e) {
            LOG.warn("[TaskStore] Failed to count log lines: {}", e.getMessage());
            return 0;
        }
    }

    // ── Get logs ─────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    public Map<String, Object> getLogs(String taskId, String logType, int historyIndex,
                                       int offset, int limit) {
        Map<String, Object> task = getTask(taskId);
        if (task == null) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", "任务不存在");
            err.put("task_id", taskId);
            return err;
        }

        if ("current".equals(logType)) {
            Object ceidObj = task.get("current_execution_id");
            String currentExecId = ceidObj != null ? String.valueOf(ceidObj) : "";
            if (currentExecId.isEmpty()) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("error", "当前无正在执行的日志");
                err.put("task_id", taskId);
                return err;
            }
            Path logPath = runsDir.resolve(taskId).resolve(currentExecId).resolve("log.json");
            List<Map<String, Object>> logs = readLog(logPath, offset, limit);
            int totalLines = getLogLineCount(logPath);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("logs", logs);
            result.put("execution_id", currentExecId);
            result.put("type", "current");
            result.put("total_lines", totalLines);
            result.put("is_running", "running".equals(String.valueOf(task.get("status"))));
            result.put("has_more", offset + logs.size() < totalLines);
            return result;
        }

        if ("history".equals(logType)) {
            Object histObj = task.get("execution_history");
            List<Map<String, Object>> history = histObj instanceof List<?> l
                    ? (List<Map<String, Object>>) (List<?>) l
                    : new ArrayList<>();
            if (history.isEmpty()) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("error", "无历史执行记录");
                err.put("task_id", taskId);
                return err;
            }
            if (historyIndex < 0 || historyIndex >= history.size()) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("error", "历史记录索引超出范围 (0-" + (history.size() - 1) + ")");
                err.put("task_id", taskId);
                return err;
            }
            List<Map<String, Object>> sorted = new ArrayList<>(history);
            sorted.sort(Comparator.comparing(r -> String.valueOf(r.getOrDefault("completed_at", "")),
                    Comparator.reverseOrder()));
            Map<String, Object> record = sorted.get(historyIndex);
            String logPathStr = String.valueOf(record.getOrDefault("log_path", ""));
            Path logPath;
            if (logPathStr.isEmpty()) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("error", "日志路径为空");
                err.put("record", record);
                return err;
            }
            logPath = Path.of(logPathStr);
            if (!Files.isRegularFile(logPath)) {
                String execId = String.valueOf(record.getOrDefault("execution_id", ""));
                logPath = runsDir.resolve(taskId).resolve(execId).resolve("log.json");
            }
            List<Map<String, Object>> logs = readLog(logPath, offset, limit);
            int totalLines = getLogLineCount(logPath);
            if (!logs.isEmpty()) {
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("logs", logs);
                result.put("execution_id", record.get("execution_id"));
                result.put("type", "history");
                result.put("completed_at", record.get("completed_at"));
                result.put("status", record.get("status"));
                result.put("total_lines", totalLines);
                result.put("has_more", offset + logs.size() < totalLines);
                return result;
            }
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", "日志文件不存在或为空");
            err.put("record", record);
            return err;
        }

        Map<String, Object> err = new LinkedHashMap<>();
        err.put("error", "未知的 log_type: " + logType);
        return err;
    }

    // ── Progress ────────────────────────────────────────────────

    public void registerRunLogStatusExtension(
            RunLogStatus.SkippedStageInferer skippedStageInferer,
            RunLogStatus.ProgressEnricher progressEnricher) {
        if (skippedStageInferer != null && !skippedStageInferers.contains(skippedStageInferer)) {
            skippedStageInferers.add(skippedStageInferer);
        }
        if (progressEnricher != null && !progressEnrichers.contains(progressEnricher)) {
            progressEnrichers.add(progressEnricher);
        }
    }

    public Map<String, Object> summarizeProgressFromLogs(List<Map<String, Object>> logs) {
        if (logs == null) {
            logs = new ArrayList<>();
        }
        return RunLogStatus.summarizeProgressFromLogs(logs,
                skippedStageInferers, progressEnrichers);
    }

    public Map<String, Object> determinePipelineStatusFromLog(Path logPath) {
        return RunLogStatus.determinePipelineStatusFromLog(logPath, skippedStageInferers);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> summarizeTaskProgress(Map<String, Object> task) {
        Path logPath = RunLogStatus.resolveLatestTaskLogPath(task, runsDir);
        if (logPath == null) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("summary", "暂无执行日志");
            List<Map<String, Object>> stages = new ArrayList<>();
            for (String stage : RunLogStatus.META_EVOLVE_STAGE_ORDER) {
                Map<String, Object> stageMap = new LinkedHashMap<>();
                stageMap.put("stage", stage);
                stageMap.put("name", RunLogStatus.STAGE_DISPLAY_NAMES.getOrDefault(stage, stage));
                stageMap.put("status", "pending");
                stageMap.put("messages", new ArrayList<>());
                stages.add(stageMap);
            }
            result.put("stages", stages);
            result.put("completed_stages", new ArrayList<>());
            result.put("current_stage", "");
            result.put("failed_stage", "");
            return result;
        }

        String taskStatus = String.valueOf(task.getOrDefault("status", ""));
        Map<String, Object> progress;
        if (RunLogStatus.TERMINAL_STATUSES.contains(taskStatus)) {
            List<Map<String, Object>> logs = readLog(logPath, 0, -1);
            progress = summarizeProgressFromLogs(logs);
        } else {
            List<Map<String, Object>> keyEvents = RunLogStatus.readKeyEventsReverse(logPath, 20);
            if (keyEvents != null && !keyEvents.isEmpty()) {
                progress = RunLogStatus.summarizeProgressFromKeyEvents(keyEvents);
            } else {
                List<Map<String, Object>> logs = readLog(logPath, 0, -1);
                progress = summarizeProgressFromLogs(logs);
            }
        }
        progress.put("log_path", String.valueOf(logPath));
        return progress;
    }

    public Map<String, Object> enrichTaskWithProgress(Map<String, Object> task) {
        Map<String, Object> enriched = new LinkedHashMap<>(task);
        enriched.put("progress", summarizeTaskProgress(task));
        return enriched;
    }

    public List<Map<String, Object>> enrichTasksWithProgress(List<Map<String, Object>> tasks) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> task : tasks) {
            result.add(enrichTaskWithProgress(task));
        }
        return result;
    }

    // ── Reconciliation ───────────────────────────────────────────

    @SuppressWarnings("unchecked")
    public boolean hasLegacyCompletedTasks() {
        Map<String, Object> data = loadTasks();
        List<Map<String, Object>> tasks = (List<Map<String, Object>>) (List<?>) data.get("tasks");
        if (tasks == null) {
            return false;
        }
        for (Map<String, Object> t : tasks) {
            String status = String.valueOf(t.getOrDefault("status", ""));
            if ("completed".equals(status) || "running".equals(status)) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    public int reconcileTaskStatuses() {
        Map<String, Object> data = loadTasks();
        List<Map<String, Object>> tasks = (List<Map<String, Object>>) (List<?>) data.get("tasks");
        if (tasks == null) {
            return 0;
        }
        int corrected = 0;
        for (Map<String, Object> task : tasks) {
            String taskId = String.valueOf(task.getOrDefault("task_id", ""));
            String oldStatus = String.valueOf(task.getOrDefault("status", ""));

            if (!List.of("completed", "success", "failed", "running").contains(oldStatus)) {
                continue;
            }

            Object histObj = task.get("execution_history");
            List<Map<String, Object>> history = histObj instanceof List<?> l
                    ? (List<Map<String, Object>>) (List<?>) l
                    : new ArrayList<>();
            Map<String, Object> latest = history.isEmpty() ? null : history.get(history.size() - 1);
            String currentExecutionId = String.valueOf(task.getOrDefault("current_execution_id", ""));
            Path logPath = RunLogStatus.resolveLatestTaskLogPath(task, runsDir);
            if (logPath == null) {
                continue;
            }

            if ("running".equals(oldStatus) && !RunLogStatus.hasTerminalSessionEvent(logPath)) {
                continue;
            }

            Map<String, Object> result = determinePipelineStatusFromLog(logPath);
            String newStatus = Boolean.TRUE.equals(result.get("failed")) ? "failed" : "success";

            if (!newStatus.equals(oldStatus)) {
                task.put("status", newStatus);
                task.put("current_execution_id", null);
                if (latest == null
                        || !currentExecutionId.equals(String.valueOf(latest.get("execution_id")))) {
                    latest = new LinkedHashMap<>();
                    latest.put("execution_id", currentExecutionId);
                    latest.put("started_at", task.get("created_at"));
                    latest.put("completed_at", Instant.now().atOffset(ZoneOffset.UTC)
                            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
                    latest.put("log_path", String.valueOf(logPath));
                    history.add(latest);
                    task.put("execution_history", history);
                }
                latest.put("status", newStatus);
                if (result.get("error") != null) {
                    latest.put("error", result.get("error"));
                }
                corrected++;
                LOG.info("[TaskStore] Reconciled task {}: {} -> {}", taskId, oldStatus, newStatus);
            }
        }

        if (corrected > 0) {
            saveTasks(data);
        }
        return corrected;
    }

    // ── Helpers ──────────────────────────────────────────────────

    private static void deleteRecursively(Path path) throws IOException {
        if (Files.isDirectory(path)) {
            try (var stream = Files.list(path)) {
                for (Path child : stream.toList()) {
                    deleteRecursively(child);
                }
            }
        }
        Files.delete(path);
    }

    public Path getDataDir() {
        return dataDir;
    }

    public Path getRunsDir() {
        return runsDir;
    }
}
