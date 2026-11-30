/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.Paths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Session operations service — fork, rewind, compact, list-turns, restore.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.session_ops_service}.
 *
 * <p>Risk decision 1 (reverse dependency agents → server): The Python module
 * imports directly from {@code jiuwenswarm.server.runtime.session.*} and
 * {@code jiuwenswarm.server.utils.diff_service}. In Java, the agents module
 * cannot depend on the server module (that would create a cycle). Instead,
 * these server-side operations are abstracted behind the {@link SessionHistorySpi}
 * and {@link DiffServiceSpi} SPI interfaces. The server module provides the
 * implementations at runtime; until wired, the SPI defaults log warnings and
 * return safe defaults.
 *
 * <p>Risk decision 9 (agent-core-java APIs not confirmed): The context rebuild
 * methods ({@code warmup_session_context}, {@code rewind_session_context},
 * {@code copy_session_state}, {@code copy_session_context}) that depend on
 * openjiuwen DeepAgent / Session / ContextEngine APIs are stubbed with TODOs.
 */
public final class SessionOpsService {

    private static final Logger LOG = LoggerFactory.getLogger(SessionOpsService.class);

    private static final String[] NON_USER_AUTHORED_TAGS = {
            "<local-command-stdout>", "<local-command-stderr>",
            "<bash-stdout>", "<bash-stderr>",
            "<task-notification>", "<tick>", "<teammate-message"
    };

    private static final Pattern FILE_CONTENT_BLOCK = Pattern.compile(
            "<file-content[^>]*>.*?</file-content>", Pattern.DOTALL);

    private static volatile SessionHistorySpi historySpi;
    private static volatile DiffServiceSpi diffServiceSpi;

    private SessionOpsService() {
    }

    /**
     * Register the server-side session history SPI implementation.
     */
    public static void setHistorySpi(SessionHistorySpi spi) {
        historySpi = spi;
    }

    /**
     * Register the server-side diff service SPI implementation.
     */
    public static void setDiffServiceSpi(DiffServiceSpi spi) {
        diffServiceSpi = spi;
    }

    private static SessionHistorySpi history() {
        if (historySpi == null) {
            LOG.warn("[SessionOpsService] SessionHistorySpi not registered — server-side operations will return defaults");
            historySpi = new DefaultHistorySpi();
        }
        return historySpi;
    }

    private static DiffServiceSpi diffService() {
        if (diffServiceSpi == null) {
            LOG.warn("[SessionOpsService] DiffServiceSpi not registered — diff operations will return defaults");
            diffServiceSpi = new DefaultDiffSpi();
        }
        return diffServiceSpi;
    }

    // ── Fork ──────────────────────────────────────────────────────────

    /**
     * Fork a session: copy history and metadata from source to a new target session.
     */
    public static Map<String, Object> forkSession(
            String sourceSessionId,
            String targetSessionId,
            String title,
            String channelId) {
        if (channelId == null || channelId.isEmpty()) {
            channelId = "tui";
        }
        Path sessionsDir = Paths.getAgentSessionsDir();
        Path sourceDir = sessionsDir.resolve(sourceSessionId);
        Path targetDir = sessionsDir.resolve(targetSessionId);

        if (!Files.isDirectory(sourceDir)) {
            throw new IllegalArgumentException("source session not found");
        }
        if (Files.isDirectory(targetDir)) {
            throw new IllegalArgumentException("target session already exists");
        }

        try {
            Files.createDirectories(targetDir);
        } catch (IOException e) {
            throw new RuntimeException("Failed to create target session directory", e);
        }

        // Copy history with forked_from annotation
        List<Map<String, Object>> historyData = new ArrayList<>();
        if (history().historyExists(sourceSessionId)) {
            try {
                List<Map<String, Object>> data = history().loadHistoryRecords(sourceSessionId);
                if (data != null) {
                    historyData = data;
                    List<Map<String, Object>> forkedRecords = new ArrayList<>();
                    for (Map<String, Object> record : data) {
                        Map<String, Object> forked = new LinkedHashMap<>(record);
                        Map<String, Object> forkedFrom = new LinkedHashMap<>();
                        forkedFrom.put("session_id", sourceSessionId);
                        forkedFrom.put("original_id", record.getOrDefault("id", ""));
                        forked.put("forked_from", forkedFrom);
                        forkedRecords.add(forked);
                    }
                    history().writeHistoryRecords(targetSessionId, forkedRecords, false);
                }
            } catch (Exception e) {
                LOG.warn("fork: failed to add forked_from to history: {}", e.getMessage());
            }
        }

        Map<String, Object> sourceMeta = history().getSessionMetadata(sourceSessionId);

        String baseName;
        if (title != null && !title.isEmpty()) {
            baseName = title;
        } else {
            Object sourceTitle = sourceMeta.get("title");
            baseName = sourceTitle instanceof String && !((String) sourceTitle).isEmpty()
                    ? (String) sourceTitle : "";
        }

        Set<String> existingTitles = new java.util.HashSet<>();
        try {
            List<Map<String, Object>> allSessions = history().getAllSessionsMetadata(500, 0);
            for (Map<String, Object> s : allSessions) {
                Object t = s.get("title");
                if (t instanceof String && !((String) t).isEmpty()) {
                    existingTitles.add((String) t);
                }
            }
        } catch (Exception e) {
            LOG.debug("fork_session: failed to get existing titles: {}", e.getMessage());
        }

        String finalTitle = getUniqueForkName(baseName, existingTitles);
        String sourceMode = sourceMeta.getOrDefault("mode", "code.normal").toString();

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("session_id", targetSessionId);
        metadata.put("channel_id", channelId);
        metadata.put("user_id", sourceMeta.getOrDefault("user_id", ""));
        metadata.put("created_at", currentTimestamp());
        metadata.put("last_message_at", sourceMeta.getOrDefault("last_message_at", 0));
        metadata.put("title", finalTitle);
        metadata.put("message_count", sourceMeta.getOrDefault("message_count", 0));
        metadata.put("mode", sourceMode);
        metadata.put("forked_from", sourceSessionId);
        metadata.put("project_id", sourceMeta.getOrDefault("project_id", ""));
        metadata.put("project_dir", sourceMeta.getOrDefault("project_dir", ""));

        Object sourceChannelMeta = sourceMeta.get("channel_metadata");
        if (sourceChannelMeta instanceof Map) {
            metadata.put("channel_metadata", new LinkedHashMap<>((Map<String, Object>) sourceChannelMeta));
        }

        history().enqueueWrite(targetSessionId, metadata);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("session_id", targetSessionId);
        result.put("source_session_id", sourceSessionId);
        result.put("title", finalTitle);
        return result;
    }

    static String getUniqueForkName(String baseName, Set<String> existingTitles) {
        String candidate = baseName.isEmpty() ? "(Branch)" : baseName + " (Branch)";
        if (!existingTitles.contains(candidate)) {
            return candidate;
        }
        Pattern pattern = baseName.isEmpty()
                ? Pattern.compile("^\\(Branch(?: (\\d+))?\\)$")
                : Pattern.compile("^" + Pattern.quote(baseName) + " \\(Branch(?: (\\d+))?\\)$");
        Set<Integer> usedNumbers = new java.util.HashSet<>(Set.of(1));
        for (String title : existingTitles) {
            Matcher m = pattern.matcher(title);
            if (m.matches()) {
                String g1 = m.group(1);
                usedNumbers.add(g1 != null ? Integer.parseInt(g1) : 1);
            }
        }
        int next = 2;
        while (usedNumbers.contains(next)) {
            next++;
        }
        return baseName.isEmpty() ? "(Branch " + next + ")" : baseName + " (Branch " + next + ")";
    }

    // ── Rewind ────────────────────────────────────────────────────────

    /**
     * Rewind a session to a specific turn: truncate history and file_ops.
     */
    public static Map<String, Object> rewindSession(String sessionId, int turnIndex) {
        if (turnIndex < 1) {
            throw new IllegalArgumentException("turn_index must be >= 1");
        }

        Path historyPath = history().getReadHistoryPath(sessionId);
        if (!Files.exists(historyPath)) {
            throw new IllegalArgumentException("session history not found");
        }

        List<Map<String, Object>> history = history().loadHistoryRecords(sessionId);
        if (history == null) {
            throw new IllegalArgumentException("invalid history format");
        }

        List<Integer> userPositions = new ArrayList<>();
        for (int i = 0; i < history.size(); i++) {
            if ("user".equals(history.get(i).get("role"))) {
                userPositions.add(i);
            }
        }

        int totalTurns = userPositions.size();
        if (totalTurns == 0) {
            throw new IllegalArgumentException("no user messages in session");
        }
        if (turnIndex > totalTurns) {
            throw new IllegalArgumentException(
                    "turn_index " + turnIndex + " exceeds total turns (" + totalTurns + ")");
        }

        int targetUserIndex = userPositions.get(turnIndex - 1);
        int cutIndex = targetUserIndex;

        String removedTurnContent = "";
        if (targetUserIndex >= 0 && targetUserIndex < history.size()) {
            Object contentObj = history.get(targetUserIndex).get("content");
            String raw = contentObj instanceof String ? (String) contentObj : String.valueOf(contentObj);
            removedTurnContent = FILE_CONTENT_BLOCK.matcher(raw).replaceAll("").trim();
        }

        Object cutTimestamp = history.get(cutIndex).get("timestamp");

        String projectDir = null;
        try {
            projectDir = diffService().resolveProjectDir(sessionId);
        } catch (Exception e) {
            LOG.warn("rewind_session: failed to resolve project_dir: {}", e.getMessage());
        }

        Map<String, Object> truncateResult = history().truncateHistoryRecords(sessionId, cutIndex);
        int remainingRecords = ((Number) truncateResult.getOrDefault("remaining_records", 0)).intValue();
        int removedRecords = ((Number) truncateResult.getOrDefault("removed_records", 0)).intValue();

        history().updateSessionMetadata(sessionId, Map.of("set_message_count", remainingRecords));

        if (cutTimestamp != null) {
            try {
                diffService().truncateFileOpsByTimestamp(sessionId, cutTimestamp, projectDir, true);
            } catch (Exception e) {
                LOG.warn("rewind_session: failed to truncate file_ops: {}", e.getMessage());
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("session_id", sessionId);
        result.put("turn_index", turnIndex);
        result.put("content", removedTurnContent);
        result.put("content_preview", removedTurnContent.isEmpty() ? "" : removedTurnContent.substring(0, Math.min(80, removedTurnContent.length())));
        result.put("remaining_records", remainingRecords);
        result.put("removed_records", removedRecords);
        return result;
    }

    // ── Compact ───────────────────────────────────────────────────────

    /**
     * Compact (summarize) a range of session history.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> compactPartialSession(
            String sessionId,
            int turnIndex,
            String direction,
            String llmSummary) {
        if (direction == null || direction.isEmpty()) {
            direction = "from";
        }
        if (turnIndex < 1) {
            throw new IllegalArgumentException("turn_index must be >= 1");
        }

        Path historyPath = history().getReadHistoryPath(sessionId);
        if (!Files.exists(historyPath)) {
            throw new IllegalArgumentException("session history not found");
        }

        List<Map<String, Object>> historyList = history().loadHistoryRecords(sessionId);
        if (historyList == null) {
            throw new IllegalArgumentException("invalid history format");
        }

        List<Integer> userPositions = new ArrayList<>();
        for (int i = 0; i < historyList.size(); i++) {
            if ("user".equals(historyList.get(i).get("role"))) {
                userPositions.add(i);
            }
        }

        int totalTurns = userPositions.size();
        if (totalTurns == 0) {
            throw new IllegalArgumentException("no user messages in session");
        }
        if (turnIndex > totalTurns) {
            throw new IllegalArgumentException(
                    "turn_index " + turnIndex + " exceeds total turns (" + totalTurns + ")");
        }

        int targetUserIndex = userPositions.get(turnIndex - 1);

        String removedTurnContent = "";
        if (targetUserIndex >= 0 && targetUserIndex < historyList.size()) {
            Object contentObj = historyList.get(targetUserIndex).get("content");
            String raw = contentObj instanceof String ? (String) contentObj : String.valueOf(contentObj);
            removedTurnContent = FILE_CONTENT_BLOCK.matcher(raw).replaceAll("").trim();
        }

        int summarizedCount;
        int remaining;
        int removed;

        if ("from".equals(direction)) {
            Object cutTimestamp = historyList.get(targetUserIndex).get("timestamp");
            summarizedCount = historyList.size() - targetUserIndex;

            String compactProjectDir = null;
            try {
                compactProjectDir = diffService().resolveProjectDir(sessionId);
            } catch (Exception e) {
                LOG.warn("compact_partial_session: failed to resolve project_dir: {}", e.getMessage());
            }

            Map<String, Object> result = history().truncateHistoryRecords(sessionId, targetUserIndex);
            remaining = ((Number) result.getOrDefault("remaining_records", 0)).intValue();
            removed = ((Number) result.getOrDefault("removed_records", 0)).intValue();

            if (cutTimestamp != null) {
                try {
                    diffService().truncateFileOpsByTimestamp(sessionId, cutTimestamp, compactProjectDir, true);
                } catch (Exception e) {
                    LOG.warn("compact_partial_session: failed to truncate file_ops: {}", e.getMessage());
                }
            }
        } else if ("up_to".equals(direction)) {
            List<Map<String, Object>> kept = historyList.subList(targetUserIndex, historyList.size());
            summarizedCount = targetUserIndex;
            removed = summarizedCount;
            remaining = kept.size();
            history().writeRecordsToPath(historyPath, new ArrayList<>(kept));
        } else {
            throw new IllegalArgumentException("unknown direction: " + direction);
        }

        history().updateSessionMetadata(sessionId, Map.of("set_message_count", remaining));

        String requestId = UUID.randomUUID().toString();
        double now = Instant.now().toEpochMilli() / 1000.0;

        String shortText = "from".equals(direction)
                ? "Summarized " + summarizedCount + " messages from this point."
                : "Summarized " + summarizedCount + " messages up to this point.";

        Map<String, Object> boundaryRecord = new LinkedHashMap<>();
        boundaryRecord.put("id", requestId + ":assistant");
        boundaryRecord.put("role", "assistant");
        boundaryRecord.put("request_id", requestId);
        boundaryRecord.put("channel_id", "tui");
        boundaryRecord.put("timestamp", now);
        boundaryRecord.put("content", "Conversation compacted");
        boundaryRecord.put("event_type", "context.compact_boundary");
        Map<String, Object> boundaryMeta = new LinkedHashMap<>();
        boundaryMeta.put("trigger", "manual_rewind");
        boundaryMeta.put("direction", direction);
        boundaryMeta.put("turn_index", turnIndex);
        boundaryMeta.put("summarized_messages", summarizedCount);
        boundaryRecord.put("compact_metadata", boundaryMeta);

        Map<String, Object> summaryRecord = new LinkedHashMap<>();
        summaryRecord.put("id", requestId + ":assistant_summary");
        summaryRecord.put("role", "assistant");
        summaryRecord.put("request_id", requestId);
        summaryRecord.put("channel_id", "tui");
        summaryRecord.put("timestamp", now + 0.001);
        summaryRecord.put("content", shortText);
        summaryRecord.put("event_type", "context.rewind_summary");
        summaryRecord.put("compact_metadata", new LinkedHashMap<>(boundaryMeta));
        summaryRecord.put("is_compact_summary", true);

        List<Map<String, Object>> existing = history().loadHistoryRecords(sessionId);
        if (existing == null) existing = new ArrayList<>();
        existing.add(boundaryRecord);
        existing.add(summaryRecord);

        if (llmSummary != null && !llmSummary.isEmpty()) {
            Map<String, Object> compactSummaryRecord = new LinkedHashMap<>();
            compactSummaryRecord.put("id", requestId + ":assistant_csummary");
            compactSummaryRecord.put("role", "assistant");
            compactSummaryRecord.put("request_id", requestId);
            compactSummaryRecord.put("channel_id", "tui");
            compactSummaryRecord.put("timestamp", now + 0.002);
            compactSummaryRecord.put("content", llmSummary);
            compactSummaryRecord.put("event_type", "context.compact_summary");
            compactSummaryRecord.put("compact_metadata", new LinkedHashMap<>(boundaryMeta));
            compactSummaryRecord.put("is_compact_summary", true);
            compactSummaryRecord.put("transcript_only", true);
            existing.add(compactSummaryRecord);
        }

        history().writeRecordsToPath(historyPath, existing);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("session_id", sessionId);
        result.put("turn_index", turnIndex);
        result.put("content", removedTurnContent);
        result.put("content_preview", removedTurnContent.isEmpty() ? "" : removedTurnContent.substring(0, Math.min(80, removedTurnContent.length())));
        result.put("remaining_records", remaining + 2);
        result.put("removed_records", removed);
        result.put("summarized_messages", summarizedCount);
        result.put("direction", direction);
        return result;
    }

    // ── List turns ────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    public static Map<String, Object> listSessionTurns(String sessionId, String projectDir) {
        if (!history().historyExists(sessionId)) {
            return Map.of("turns", new ArrayList<>(), "total", 0);
        }

        List<Map<String, Object>> historyList;
        try {
            historyList = history().loadHistoryRecords(sessionId);
        } catch (Exception e) {
            LOG.warn("list_session_turns: failed to read history: {}", e.getMessage());
            return Map.of("turns", new ArrayList<>(), "total", 0);
        }

        if (historyList == null) {
            return Map.of("turns", new ArrayList<>(), "total", 0);
        }

        Map<Integer, Map<String, Object>> diffStatsMap = new ConcurrentHashMap<>();
        Map<Integer, List<Map<String, Object>>> diffFilesMap = new ConcurrentHashMap<>();
        try {
            List<Map<String, Object>> turnDiffs = diffService().getTurnDiffs(sessionId, projectDir);
            if (turnDiffs != null) {
                for (Map<String, Object> td : turnDiffs) {
                    Object tiObj = td.get("turnIndex");
                    int ti = tiObj instanceof Number ? ((Number) tiObj).intValue() : -1;
                    if (ti > 0) {
                        diffStatsMap.put(ti, (Map<String, Object>) td.getOrDefault("stats", new LinkedHashMap<>()));
                        List<Map<String, Object>> filesData = new ArrayList<>();
                        Object filesObj = td.get("files");
                        if (filesObj instanceof Map) {
                            for (Map.Entry<String, Object> entry : ((Map<String, Object>) filesObj).entrySet()) {
                                String fp = entry.getKey();
                                if (entry.getValue() instanceof Map finfo) {
                                    Map<String, Object> fileEntry = new LinkedHashMap<>();
                                    fileEntry.put("path", fp);
                                    fileEntry.put("linesAdded", finfo.getOrDefault("linesAdded", 0));
                                    fileEntry.put("linesRemoved", finfo.getOrDefault("linesRemoved", 0));
                                    fileEntry.put("isNewFile", finfo.getOrDefault("isNewFile", false));
                                    filesData.add(fileEntry);
                                }
                            }
                        }
                        diffFilesMap.put(ti, filesData);
                    }
                }
            }
        } catch (Exception e) {
            LOG.debug("list_session_turns: diff service unavailable: {}", e.getMessage());
        }

        List<Map<String, Object>> turns = new ArrayList<>();
        int userCount = 0;
        for (Map<String, Object> record : historyList) {
            if (!"user".equals(record.get("role"))) {
                continue;
            }
            userCount++;
            Object contentObj = record.get("content");
            if (contentObj instanceof String content) {
                if (!isSelectableUserMessage(content)) {
                    continue;
                }
            }
            String preview = "";
            if (contentObj instanceof String content) {
                String cleaned = FILE_CONTENT_BLOCK.matcher(content).replaceAll("").trim();
                preview = cleaned.substring(0, Math.min(80, cleaned.length()));
            }

            Map<String, Object> stats = diffStatsMap.get(userCount);
            if (stats == null) {
                stats = new LinkedHashMap<>();
                stats.put("filesChanged", 0);
                stats.put("linesAdded", 0);
                stats.put("linesRemoved", 0);
            }

            Map<String, Object> turn = new LinkedHashMap<>();
            turn.put("turn_index", userCount);
            turn.put("content_preview", preview);
            turn.put("timestamp", record.getOrDefault("timestamp", 0));
            turn.put("id", record.getOrDefault("id", ""));
            turn.put("request_id", record.getOrDefault("request_id", ""));
            turn.put("stats", stats);
            turn.put("files", diffFilesMap.getOrDefault(userCount, new ArrayList<>()));
            turns.add(turn);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("turns", turns);
        result.put("total", userCount);
        return result;
    }

    // ── Last turn info ────────────────────────────────────────────────

    public static Map<String, Object> getLastTurnInfo(String sessionId) {
        if (!history().historyExists(sessionId)) {
            return Map.of("turn_index", 0, "timestamp", 0.0);
        }

        List<Map<String, Object>> historyList;
        try {
            historyList = history().loadHistoryRecords(sessionId);
        } catch (Exception e) {
            LOG.warn("get_last_turn_info: failed to read history: {}", e.getMessage());
            return Map.of("turn_index", 0, "timestamp", 0.0);
        }

        if (historyList == null) {
            return Map.of("turn_index", 0, "timestamp", 0.0);
        }

        int userCount = 0;
        double lastTimestamp = 0.0;
        for (Map<String, Object> record : historyList) {
            if (!"user".equals(record.get("role"))) {
                continue;
            }
            userCount++;
            Object ts = record.get("timestamp");
            if (ts instanceof Number) {
                lastTimestamp = ((Number) ts).doubleValue();
            }
        }

        return Map.of("turn_index", userCount, "timestamp", lastTimestamp);
    }

    // ── Restore / Redo ────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    public static Map<String, Object> restoreSessionFiles(
            String sessionId, int turnIndex, String projectDir, List<String> extraHistoryRoots) {
        Map<String, Object> filesToRestore = diffService().getFilesToRestore(
                sessionId, turnIndex, projectDir, extraHistoryRoots);

        if (filesToRestore == null || filesToRestore.isEmpty()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("session_id", sessionId);
            r.put("turn_index", turnIndex);
            r.put("restored_files", new ArrayList<>());
            r.put("deleted_files", new ArrayList<>());
            r.put("errors", new ArrayList<>());
            return r;
        }

        List<String> restored = new ArrayList<>();
        List<String> deleted = new ArrayList<>();
        List<Map<String, String>> errors = new ArrayList<>();

        for (Map.Entry<String, Object> entry : filesToRestore.entrySet()) {
            String filePath = entry.getKey();
            if (!(entry.getValue() instanceof Map info)) continue;
            Path path = java.nio.file.Paths.get(filePath);
            try {
                String action = String.valueOf(info.get("action"));
                if ("write".equals(action)) {
                    Path parent = path.getParent();
                    if (parent != null) Files.createDirectories(parent);
                    Files.writeString(path, String.valueOf(info.get("restore_content")),
                            StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.CREATE);
                    restored.add(filePath);
                } else if ("delete".equals(action)) {
                    if (Files.exists(path)) {
                        Files.delete(path);
                        deleted.add(filePath);
                    }
                }
            } catch (Exception e) {
                Map<String, String> err = new LinkedHashMap<>();
                err.put("file", filePath);
                err.put("error", e.getMessage());
                errors.add(err);
                LOG.warn("restore_session_files: failed to restore {}: {}", filePath, e.getMessage());
            }
        }

        LOG.info("restore_session_files: session={} turn={} restored={} deleted={} errors={}",
                sessionId, turnIndex, restored.size(), deleted.size(), errors.size());

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("session_id", sessionId);
        r.put("turn_index", turnIndex);
        r.put("restored_files", restored);
        r.put("deleted_files", deleted);
        r.put("errors", errors);
        return r;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> redoSessionFiles(
            String sessionId, int turnIndex, String projectDir, List<String> extraHistoryRoots) {
        Map<String, Object> filesToRedo = diffService().getFilesToRedo(
                sessionId, turnIndex, projectDir, extraHistoryRoots);

        if (filesToRedo == null || filesToRedo.isEmpty()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("session_id", sessionId);
            r.put("turn_index", turnIndex);
            r.put("redone_files", new ArrayList<>());
            r.put("deleted_files", new ArrayList<>());
            r.put("errors", new ArrayList<>());
            return r;
        }

        List<String> redone = new ArrayList<>();
        List<String> deleted = new ArrayList<>();
        List<Map<String, String>> errors = new ArrayList<>();

        for (Map.Entry<String, Object> entry : filesToRedo.entrySet()) {
            String filePath = entry.getKey();
            if (!(entry.getValue() instanceof Map info)) continue;
            Path path = java.nio.file.Paths.get(filePath);
            try {
                String action = String.valueOf(info.get("action"));
                if ("write".equals(action)) {
                    Path parent = path.getParent();
                    if (parent != null) Files.createDirectories(parent);
                    Files.writeString(path, String.valueOf(info.get("content")),
                            StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.CREATE);
                    redone.add(filePath);
                } else if ("delete".equals(action)) {
                    if (Files.exists(path)) {
                        Files.delete(path);
                    }
                    deleted.add(filePath);
                }
            } catch (Exception e) {
                Map<String, String> err = new LinkedHashMap<>();
                err.put("file", filePath);
                err.put("error", e.getMessage());
                errors.add(err);
                LOG.warn("redo_session_files: failed to redo {}: {}", filePath, e.getMessage());
            }
        }

        LOG.info("redo_session_files: session={} turn={} redone={} deleted={} errors={}",
                sessionId, turnIndex, redone.size(), deleted.size(), errors.size());

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("session_id", sessionId);
        r.put("turn_index", turnIndex);
        r.put("redone_files", redone);
        r.put("deleted_files", deleted);
        r.put("errors", errors);
        return r;
    }

    // ── Context rebuild (stubs — risk decision 9) ─────────────────────

    /**
     * Restart-safe restore of context_engine messages from on-disk history.
     *
     * <p>Risk decision 9: DeepAgent / ContextEngine APIs not yet available
     * in agent-core-java. Returns {@code false} until wired.
     */
    public static boolean warmupSessionContext(Object deepAgent, String sessionId) {
        LOG.warn("[SessionOpsService] warmup_session_context: stubbed — agent-core-java not wired");
        return false;
    }

    /**
     * Rebuild context_engine from truncated history.json and persist to checkpointer.
     *
     * <p>Risk decision 9: DeepAgent / ContextEngine APIs not yet available.
     * Returns {@code false} until wired.
     */
    public static boolean rewindSessionContext(Object deepAgent, String sessionId, int turnIndex) {
        LOG.warn("[SessionOpsService] rewind_session_context: stubbed — agent-core-java not wired");
        return false;
    }

    /**
     * Copy DeepAgentState from source to target session via Checkpointer.
     *
     * <p>Risk decision 9: Checkpointer APIs not yet available.
     * Returns {@code false} until wired.
     */
    public static boolean copySessionState(String sourceSessionId, String targetSessionId,
                                           Object card, Object deepAgent) {
        LOG.warn("[SessionOpsService] copy_session_state: stubbed — agent-core-java not wired");
        return false;
    }

    /**
     * Copy in-memory conversation context from source to target session.
     *
     * <p>Risk decision 9: DeepAgent.get_current_context not yet available.
     * Returns {@code false} until wired.
     */
    public static boolean copySessionContext(Object deepAgent, String sourceSessionId, String targetSessionId) {
        LOG.warn("[SessionOpsService] copy_session_context: stubbed — agent-core-java not wired");
        return false;
    }

    // ── Helpers ───────────────────────────────────────────────────────

    private static boolean isSelectableUserMessage(String content) {
        for (String tag : NON_USER_AUTHORED_TAGS) {
            if (content.contains(tag)) {
                return false;
            }
        }
        return true;
    }

    private static String currentTimestamp() {
        return java.time.OffsetDateTime.now().toString();
    }

    // ── SPI interfaces (risk decision 1) ──────────────────────────────

    /**
     * SPI for server-side session history operations.
     *
     * <p>The server module registers an implementation via
     * {@link #setHistorySpi(SessionHistorySpi)} to provide the actual
     * history.jsonl read/write/truncate operations.
     */
    public interface SessionHistorySpi {
        boolean historyExists(String sessionId);
        List<Map<String, Object>> loadHistoryRecords(String sessionId);
        void writeHistoryRecords(String sessionId, List<Map<String, Object>> records, boolean preserveExistingFormat);
        void writeRecordsToPath(Path historyPath, List<Map<String, Object>> records);
        Path getReadHistoryPath(String sessionId);
        Map<String, Object> truncateHistoryRecords(String sessionId, int cutIndex);
        Map<String, Object> getSessionMetadata(String sessionId);
        List<Map<String, Object>> getAllSessionsMetadata(int limit, int offset);
        void enqueueWrite(String sessionId, Map<String, Object> metadata);
        void updateSessionMetadata(String sessionId, Map<String, Object> updates);
    }

    /**
     * SPI for server-side diff service operations.
     *
     * <p>The server module registers an implementation via
     * {@link #setDiffServiceSpi(DiffServiceSpi)}.
     */
    public interface DiffServiceSpi {
        String resolveProjectDir(String sessionId);
        void truncateFileOpsByTimestamp(String sessionId, Object cutTimestamp, String projectDir, boolean soft);
        List<Map<String, Object>> getTurnDiffs(String sessionId, String projectDir);
        Map<String, Object> getFilesToRestore(String sessionId, int turnIndex, String projectDir, List<String> extraHistoryRoots);
        Map<String, Object> getFilesToRedo(String sessionId, int turnIndex, String projectDir, List<String> extraHistoryRoots);
    }

    // ── Default SPI implementations (safe no-ops) ────────────────────

    private static final class DefaultHistorySpi implements SessionHistorySpi {
        @Override public boolean historyExists(String sessionId) { return false; }
        @Override public List<Map<String, Object>> loadHistoryRecords(String sessionId) { return new ArrayList<>(); }
        @Override public void writeHistoryRecords(String sessionId, List<Map<String, Object>> records, boolean preserveExistingFormat) { }
        @Override public void writeRecordsToPath(Path historyPath, List<Map<String, Object>> records) { }
        @Override public Path getReadHistoryPath(String sessionId) {
            return Paths.getAgentSessionsDir().resolve(sessionId).resolve("history.jsonl");
        }
        @Override public Map<String, Object> truncateHistoryRecords(String sessionId, int cutIndex) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("remaining_records", 0);
            r.put("removed_records", 0);
            return r;
        }
        @Override public Map<String, Object> getSessionMetadata(String sessionId) { return new LinkedHashMap<>(); }
        @Override public List<Map<String, Object>> getAllSessionsMetadata(int limit, int offset) { return new ArrayList<>(); }
        @Override public void enqueueWrite(String sessionId, Map<String, Object> metadata) { }
        @Override public void updateSessionMetadata(String sessionId, Map<String, Object> updates) { }
    }

    private static final class DefaultDiffSpi implements DiffServiceSpi {
        @Override public String resolveProjectDir(String sessionId) { return null; }
        @Override public void truncateFileOpsByTimestamp(String sessionId, Object cutTimestamp, String projectDir, boolean soft) { }
        @Override public List<Map<String, Object>> getTurnDiffs(String sessionId, String projectDir) { return new ArrayList<>(); }
        @Override public Map<String, Object> getFilesToRestore(String sessionId, int turnIndex, String projectDir, List<String> extraHistoryRoots) { return new LinkedHashMap<>(); }
        @Override public Map<String, Object> getFilesToRedo(String sessionId, int turnIndex, String projectDir, List<String> extraHistoryRoots) { return new LinkedHashMap<>(); }
    }
}
