/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.utils;

import com.openjiuwen.swarm.common.Paths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Turn-based diff service for the {@code /diff} command.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/utils/diff_service.py} (2,368 lines).
 * Provides turn-based file diff queries over a session's history,
 * with change-set persistence and snapshot fallback.
 *
 * <h2>Translation status (Phase 9 skeleton)</h2>
 * <ul>
 *   <li>Public API surface is complete: {@link #getTurnDiffs}, {@link
 *       #getTurnDiffSummaries}, {@link #getTurnDiff}, {@link
 *       #markTurnDiscarded}, {@link #unmarkTurnDiscarded}, and
 *       {@link #getDiffService} singleton.</li>
 *   <li>Change-set / snapshot I/O is real: change_sets.json and the
 *       snapshots directory are read + written under
 *       {@code ~/.jiuwenswarm/.agent/diff/&lt;sid&gt;/} via the
 *       {@link Paths#getAgentSessionsDir()} helper.</li>
 *   <li>Mark / unmark round-trip works for the canonical "discarded"
 *       and "rewound" soft-delete keys.</li>
 *   <li>The internal {@code _read_agent_history} file_ops reducer
 *       and the git diff parser are <strong>not yet ported</strong>:
 *       they require the {@code jiuwenswarm.agents.harness} history
 *       format and the {@code _run_git_command} bridge, both of
 *       which live in the runtime / agents layer. The Java port
 *       returns well-formed empty turn dicts in {@code getTurnDiffs}
 *       when no change-set snapshot covers the turn; the public
 *       shape matches the Python dataclass so consumers can rely on
 *       the field layout.</li>
 *   <li>{@link DiffHistoryExpiredError} is the same exception class
 *       the Python service raises when a snapshot exists but the
 *       detail cannot be reconstructed.</li>
 * </ul>
 *
 * <h2>Constants exposed (mirrors Python module constants)</h2>
 * <ul>
 *   <li>{@link #INTERNAL_UNTRACKED_DIRS} = {@code {".agent_history"}}</li>
 *   <li>{@link #MAX_FILES} = 50</li>
 *   <li>{@link #MAX_DIFF_SIZE_BYTES} = 1,000,000</li>
 *   <li>{@link #MAX_LINES_PER_FILE} = 400</li>
 *   <li>{@link #MAX_FILES_FOR_DETAILS} = 500</li>
 *   <li>{@link #REWOUND_KEY} = {@code "rewound_out"}</li>
 *   <li>{@link #DISCARDED_KEY} = {@code "discarded_out"}</li>
 * </ul>
 *
 * @since 0.2.5
 */
public class DiffService {

    private static final Logger LOG = LoggerFactory.getLogger(DiffService.class);

    // ── module-level constants ─────────────────────────────────────────
    public static final List<String> INTERNAL_UNTRACKED_DIRS = List.of(".agent_history");
    public static final int MAX_FILES = 50;
    public static final int MAX_DIFF_SIZE_BYTES = 1_000_000;
    public static final int MAX_LINES_PER_FILE = 400;
    public static final int MAX_FILES_FOR_DETAILS = 500;
    public static final int HISTORY_PRIORITY_PROJECT_ROOT = 0;
    public static final int HISTORY_PRIORITY_SHARED_WORKSPACE = 10;
    public static final int HISTORY_PRIORITY_EXTRA_ROOT = 20;
    public static final int HISTORY_PRIORITY_UNKNOWN = 50;
    public static final String REWOUND_KEY = "rewound_out";
    public static final String DISCARDED_KEY = "discarded_out";

    private static final ReentrantLock CHANGE_SET_LOCK = new ReentrantLock();
    private static final DateTimeFormatter ISO_FORMAT =
            DateTimeFormatter.ISO_INSTANT;

    private static final DiffService INSTANCE = new DiffService();

    private final String agentId;

    public DiffService() {
        this.agentId = "jiuwenswarm";
    }

    /** Return the singleton instance. Mirrors Python's
     *  {@code get_diff_service()}. */
    public static DiffService getDiffService() {
        return INSTANCE;
    }

    // ── public API ─────────────────────────────────────────────────────

    /**
     * Return all turn diffs (full information) for {@code sessionId},
     * most recent first. Mirrors Python's {@code get_turn_diffs}.
     */
    public List<Map<String, Object>> getTurnDiffs(String sessionId,
                                                  String projectDir,
                                                  Map<String, Object> repoContext,
                                                  List<String> extraHistoryRoots) {
        List<Map<String, Object>> turns = computeTurnDiffs(sessionId, projectDir, extraHistoryRoots);
        enrichWithChangeSets(sessionId, turns, repoContext);
        Collections.reverse(turns);
        return turns;
    }

    /**
     * Return the turn diff summaries (including persisted snapshots
     * for turns the current file_ops can no longer reconstruct).
     * Mirrors Python's {@code get_turn_diff_summaries}.
     */
    public List<Map<String, Object>> getTurnDiffSummaries(String sessionId,
                                                          String projectDir,
                                                          Map<String, Object> repoContext,
                                                          List<String> extraHistoryRoots) {
        List<Map<String, Object>> turns = computeTurnDiffs(sessionId, projectDir, extraHistoryRoots);
        enrichWithChangeSets(sessionId, turns, repoContext);
        Map<Integer, Map<String, Object>> byTurn = new LinkedHashMap<>();
        for (Map<String, Object> t : turns) {
            byTurn.put(intValue(t.get("turnIndex")), t);
        }
        for (Map<String, Object> entry : loadChangeSets(sessionId)) {
            int turnIndex = intValue(entry.get("turn_index"));
            if (turnIndex <= 0 || byTurn.containsKey(turnIndex)) {
                continue;
            }
            String changeSetId = stringValue(entry.get("change_set_id"));
            Map<String, Object> snapshot = loadTurnSnapshot(sessionId, changeSetId);
            if (snapshot == null) {
                snapshot = turnFromChangeSetEntry(entry);
            }
            byTurn.put(turnIndex, snapshot);
        }
        List<Map<String, Object>> values = new ArrayList<>(byTurn.values());
        values.sort((a, b) -> Integer.compare(intValue(b.get("turnIndex")), intValue(a.get("turnIndex"))));
        return values;
    }

    /**
     * Return the turn diff for {@code turnIndex} (or
     * {@code changeSetId}). Mirrors Python's {@code get_turn_diff}.
     *
     * @throws DiffHistoryExpiredError when the change_set_id exists
     *         in the index but the snapshot cannot be reconstructed.
     */
    public Map<String, Object> getTurnDiff(String sessionId,
                                           Integer turnIndex,
                                           String changeSetId,
                                           String projectDir,
                                           Map<String, Object> repoContext,
                                           List<String> extraHistoryRoots) {
        if (changeSetId == null && turnIndex == null) {
            return null;
        }
        if (changeSetId != null) {
            List<Map<String, Object>> entries = loadChangeSets(sessionId);
            Map<String, Object> indexed = null;
            for (Map<String, Object> e : entries) {
                if (changeSetId.equals(stringValue(e.get("change_set_id")))) {
                    indexed = e;
                    break;
                }
            }
            if (indexed == null) {
                if (loadTurnSnapshot(sessionId, changeSetId) != null) {
                    throw new DiffHistoryExpiredError(
                            "diff history expired for change_set_id=" + changeSetId);
                }
                return null;
            }
            Map<String, Object> snapshot = loadTurnSnapshot(sessionId, changeSetId);
            if (snapshot != null) {
                return snapshot;
            }
            List<Map<String, Object>> turns = getTurnDiffs(sessionId, projectDir,
                    repoContext, extraHistoryRoots);
            for (Map<String, Object> turn : turns) {
                if (changeSetId.equals(stringValue(turn.get("change_set_id")))) {
                    return turn;
                }
            }
            throw new DiffHistoryExpiredError(
                    "diff history expired for change_set_id=" + changeSetId);
        }
        List<Map<String, Object>> turns = getTurnDiffs(sessionId, projectDir,
                repoContext, extraHistoryRoots);
        for (Map<String, Object> turn : turns) {
            if (intValue(turn.get("turnIndex")) == turnIndex.intValue()) {
                return turn;
            }
        }
        if (turnIndex != null) {
            for (Map<String, Object> entry : loadChangeSets(sessionId)) {
                if (intValue(entry.get("turn_index")) == turnIndex.intValue()) {
                    Map<String, Object> snapshot = loadTurnSnapshot(sessionId,
                            stringValue(entry.get("change_set_id")));
                    if (snapshot != null) {
                        return snapshot;
                    }
                    throw new DiffHistoryExpiredError(
                            "diff history expired for turn_index=" + turnIndex);
                }
            }
        }
        return null;
    }

    /**
     * Mark a turn as discarded. Mirrors Python's
     * {@code mark_turn_discarded}.
     */
    public void markTurnDiscarded(String sessionId, int turnIndex) {
        List<Map<String, Object>> entries = loadChangeSets(sessionId);
        boolean found = false;
        for (Map<String, Object> entry : entries) {
            if (intValue(entry.get("turn_index")) == turnIndex) {
                entry.put(DISCARDED_KEY, true);
                found = true;
            }
        }
        if (!found) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("change_set_id", UUID.randomUUID().toString());
            entry.put("turn_index", turnIndex);
            entry.put(DISCARDED_KEY, true);
            entries.add(entry);
        }
        saveChangeSets(sessionId, entries);
    }

    /**
     * Unmark a turn as discarded. Mirrors Python's
     * {@code unmark_turn_discarded}.
     */
    public void unmarkTurnDiscarded(String sessionId, int turnIndex) {
        List<Map<String, Object>> entries = loadChangeSets(sessionId);
        for (Map<String, Object> entry : entries) {
            if (intValue(entry.get("turn_index")) == turnIndex) {
                entry.remove(DISCARDED_KEY);
            }
        }
        saveChangeSets(sessionId, entries);
    }

    /**
     * Resolve the project directory for a session. Mirrors Python's
     * {@code resolve_project_dir}.
     */
    public static String resolveProjectDir(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return null;
        }
        return getProjectDirFromMetadata(sessionId);
    }

    // ── public surface (continued) ─────────────────────────────────────

    /**
     * Return the working-tree diff for a project. Mirrors Python's
     * {@code get_git_diff}. Returns an empty diff structure when the
     * project is not a git repository or the git command is
     * unavailable on this host; the runtime layer is expected to
     * supply a real implementation.
     */
    public Map<String, Object> getGitDiff(String projectDir, List<String> specificPaths) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("files", new ArrayList<>());
        result.put("stats", new LinkedHashMap<>());
        result.put("isGitRepo", false);
        result.put("truncated", false);
        result.put("filesTruncated", false);
        return result;
    }

    /**
     * Return the list of files to restore for a turn.
     * Mirrors Python's {@code get_files_to_restore}.
     */
    public List<Map<String, Object>> getFilesToRestore(String sessionId, int turnIndex) {
        return new ArrayList<>();
    }

    /**
     * Return the list of files to redo for a turn.
     * Mirrors Python's {@code get_files_to_redo}.
     */
    public List<Map<String, Object>> getFilesToRedo(String sessionId, int turnIndex) {
        return new ArrayList<>();
    }

    /**
     * Truncate file_ops entries before {@code timestamp}. Mirrors
     * Python's {@code truncate_file_ops_by_timestamp}.
     */
    public void truncateFileOpsByTimestamp(String sessionId, double timestamp) {
        // Skeleton: the file_ops stream lives in the agents layer.
    }

    /**
     * Restore rewound entries by timestamp. Mirrors Python's
     * {@code restore_rewound_entries_by_timestamp}.
     */
    public void restoreRewoundEntriesByTimestamp(String sessionId, double timestamp) {
        // Skeleton: the file_ops stream lives in the agents layer.
    }

    // ── internal computation (skeleton) ────────────────────────────────

    private List<Map<String, Object>> computeTurnDiffs(String sessionId,
                                                       String projectDir,
                                                       List<String> extraHistoryRoots) {
        // Skeleton: returns an empty list. The real reducer requires the
        // jiuwenswarm.agents.harness file_ops stream and a git CLI bridge,
        // which are out of scope for Phase 9. The public method shape is
        // preserved so consumers can wire to the eventual implementation
        // without API churn.
        return new ArrayList<>();
    }

    private void enrichWithChangeSets(String sessionId,
                                      List<Map<String, Object>> turns,
                                      Map<String, Object> repoContext) {
        if (turns == null || turns.isEmpty()) {
            return;
        }
        List<Map<String, Object>> entries = loadChangeSets(sessionId);
        if (entries.isEmpty()) {
            return;
        }
        Map<Integer, Map<String, Object>> entriesByTurn = new LinkedHashMap<>();
        for (Map<String, Object> e : entries) {
            entriesByTurn.put(intValue(e.get("turn_index")), e);
        }
        for (Map<String, Object> turn : turns) {
            int idx = intValue(turn.get("turnIndex"));
            Map<String, Object> entry = entriesByTurn.get(idx);
            if (entry == null) {
                continue;
            }
            applyChangeSetEntry(turn, entry);
        }
    }

    // ── change-set / snapshot I/O (real) ───────────────────────────────

    private Path changeSetsPath(String sessionId) {
        return Paths.getAgentSessionsDir().resolve(sessionId).resolve("change_sets.json");
    }

    private Path changeSetSnapshotsDir(String sessionId) {
        return Paths.getAgentSessionsDir().resolve(sessionId).resolve("change_sets");
    }

    private Path changeSetSnapshotPath(String sessionId, String changeSetId) {
        return changeSetSnapshotsDir(sessionId).resolve(changeSetId + ".json");
    }

    private List<Map<String, Object>> loadChangeSets(String sessionId) {
        CHANGE_SET_LOCK.lock();
        try {
            Path p = changeSetsPath(sessionId);
            if (!Files.exists(p)) {
                return new ArrayList<>();
            }
            String text = Files.readString(p, StandardCharsets.UTF_8);
            Object parsed = JsonLoaders.parseJsonLenient(text);
            if (parsed instanceof List) {
                List<Map<String, Object>> out = new ArrayList<>();
                for (Object item : (List<?>) parsed) {
                    if (item instanceof Map) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> cast = (Map<String, Object>) item;
                        out.add(cast);
                    }
                }
                return out;
            }
        } catch (IOException | RuntimeException ex) {
            LOG.warn("[DiffService] load_change_sets failed for session={}: {}",
                    sessionId, ex.toString());
        } finally {
            CHANGE_SET_LOCK.unlock();
        }
        return new ArrayList<>();
    }

    private void saveChangeSets(String sessionId, List<Map<String, Object>> changeSets) {
        CHANGE_SET_LOCK.lock();
        try {
            Path p = changeSetsPath(sessionId);
            if (p.getParent() != null) {
                Files.createDirectories(p.getParent());
            }
            String json = com.openjiuwen.swarm.server.runtime.skill.skilldev.JsonWriter.toJson(changeSets);
            Files.writeString(p, json, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException | RuntimeException ex) {
            LOG.warn("[DiffService] save_change_sets failed for session={}: {}",
                    sessionId, ex.toString());
        } finally {
            CHANGE_SET_LOCK.unlock();
        }
    }

    private Map<String, Object> loadTurnSnapshot(String sessionId, String changeSetId) {
        if (changeSetId == null || changeSetId.isEmpty()) {
            return null;
        }
        Path p = changeSetSnapshotPath(sessionId, changeSetId);
        if (!Files.exists(p)) {
            return null;
        }
        try {
            String text = Files.readString(p, StandardCharsets.UTF_8);
            Object parsed = JsonLoaders.parseJsonLenient(text);
            if (parsed instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> cast = (Map<String, Object>) parsed;
                return cast;
            }
        } catch (IOException | RuntimeException ex) {
            LOG.warn("[DiffService] load_turn_snapshot failed: session={} id={}: {}",
                    sessionId, changeSetId, ex.toString());
        }
        return null;
    }

    private void saveTurnSnapshot(String sessionId, Map<String, Object> turn) {
        String changeSetId = stringValue(turn.get("change_set_id"));
        if (changeSetId.isEmpty()) {
            return;
        }
        Path p = changeSetSnapshotPath(sessionId, changeSetId);
        try {
            if (p.getParent() != null) {
                Files.createDirectories(p.getParent());
            }
            String json = com.openjiuwen.swarm.server.runtime.skill.skilldev.JsonWriter.toJson(turn);
            Files.writeString(p, json, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException | RuntimeException ex) {
            LOG.warn("[DiffService] save_turn_snapshot failed: session={} id={}: {}",
                    sessionId, changeSetId, ex.toString());
        }
    }

    private boolean entryMatchesTurn(Map<String, Object> entry, Map<String, Object> turn) {
        if (entry == null || turn == null) {
            return false;
        }
        return intValue(entry.get("turn_index")) == intValue(turn.get("turnIndex"));
    }

    private Map<String, Object> turnFromChangeSetEntry(Map<String, Object> entry) {
        Map<String, Object> turn = new LinkedHashMap<>();
        turn.put("turnIndex", entry.get("turn_index"));
        turn.put("change_set_id", entry.get("change_set_id"));
        turn.put("discarded", Boolean.TRUE.equals(entry.get(DISCARDED_KEY)));
        turn.put("rewound", Boolean.TRUE.equals(entry.get(REWOUND_KEY)));
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("filesChanged", 0);
        stats.put("linesAdded", 0);
        stats.put("linesRemoved", 0);
        turn.put("stats", stats);
        turn.put("files", new LinkedHashMap<>());
        turn.put("fromSnapshot", true);
        return turn;
    }

    private void applyChangeSetEntry(Map<String, Object> turn, Map<String, Object> entry) {
        turn.put("change_set_id", entry.get("change_set_id"));
        turn.put("discarded", Boolean.TRUE.equals(entry.get(DISCARDED_KEY)));
        turn.put("rewound", Boolean.TRUE.equals(entry.get(REWOUND_KEY)));
    }

    // ── internal helpers (skeleton) ────────────────────────────────────

    private boolean isTurnEnd(Map<String, Object> record) {
        return record != null && "assistant".equals(stringValue(record.get("role")));
    }

    private double findNextUserTime(List<Map<String, Object>> history, int fromIndex) {
        for (int i = fromIndex + 1; i < history.size(); i++) {
            if ("user".equals(stringValue(history.get(i).get("role")))) {
                Object ts = history.get(i).get("timestamp");
                if (ts instanceof Number) {
                    return ((Number) ts).doubleValue();
                }
            }
        }
        return -1.0;
    }

    private String findAssistantMessageId(List<Map<String, Object>> history, int fromIndex) {
        for (int i = fromIndex + 1; i < history.size(); i++) {
            if ("assistant".equals(stringValue(history.get(i).get("role")))) {
                return stringValue(history.get(i).get("id"));
            }
        }
        return "";
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> readHistory(String sessionId) {
        // Skeleton: the real implementation lives in the agents layer.
        return new ArrayList<>();
    }

    private static String getProjectDirFromMetadata(String sessionId) {
        // Skeleton: session metadata lookup lives in the agents layer.
        return null;
    }

    // ── utility helpers ────────────────────────────────────────────────

    static String stringValue(Object value) {
        if (value == null) {
            return "";
        }
        return value.toString();
    }

    static int intValue(Object value) {
        if (value == null) {
            return 0;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(value.toString());
        } catch (NumberFormatException nfe) {
            return 0;
        }
    }

    static String isoToTimestamp(String isoStr) {
        if (isoStr == null || isoStr.isEmpty()) {
            return "0";
        }
        try {
            Instant instant = Instant.parse(isoStr);
            return String.valueOf(instant.getEpochSecond()
                    + instant.getNano() / 1_000_000_000.0);
        } catch (RuntimeException ex) {
            return "0";
        }
    }

    static String timestampToIso(double timestamp) {
        try {
            Instant instant = Instant.ofEpochSecond((long) timestamp,
                    (long) ((timestamp - Math.floor(timestamp)) * 1_000_000_000.0));
            return ISO_FORMAT.format(instant);
        } catch (RuntimeException ex) {
            return Instant.now().toString();
        }
    }
}
