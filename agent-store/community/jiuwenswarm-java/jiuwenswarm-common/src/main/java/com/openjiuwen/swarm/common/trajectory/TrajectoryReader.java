/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.trajectory;

import com.openjiuwen.swarm.common.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-side query API over the shared per-session trajectory databases.
 *
 * <p>Produces exactly the payload shapes the WebUI trajectory client
 * validates: subject summaries, paged detail records with inline OTLP,
 * per-session token usage, stream frames and the export archive. The Gateway
 * process calls these methods directly against the data directory the
 * AgentServer writes.</p>
 *
 * @since 0.2.5
 */
public final class TrajectoryReader {

    private static final Logger LOG = LoggerFactory.getLogger(TrajectoryReader.class);

    private static final int MAX_RECORDS_PAGE = 1000;
    private static final int MAX_FRAMES_PAGE = 2000;
    /**
     * Placeholder epoch for sessions whose database does not exist yet; the
     * WebUI requires a non-empty epoch and rebuilds whenever it changes, so a
     * real store later produces a different value by construction.
     */
    private static final String EMPTY_STORE_EPOCH = "empty";

    private final Path dbRoot;

    /**
     * Create a reader over the given database root.
     *
     * @param dbRoot trajectory database root directory
     */
    public TrajectoryReader(Path dbRoot) {
        this.dbRoot = dbRoot;
    }

    /**
     * List execution subjects of one session with their record counts and
     * watermarks.
     *
     * @param sessionId session id
     * @return response payload matching {@code GET .../subjects}
     */
    public Map<String, Object> listSubjects(String sessionId) {
        Path db = TrajectoryPaths.sessionDatabase(dbRoot, sessionId);
        if (!Files.exists(db)) {
            return emptySubjects(sessionId);
        }
        List<Map<String, Object>> items = new ArrayList<>();
        String sql = "SELECT COALESCE(execution_subject_id, 'main') AS subject_id,"
                + " MAX(execution_subject_display_name) AS display_name,"
                + " MAX(execution_subject_kind) AS kind,"
                + " MAX(execution_subject_parent_id) AS parent_id,"
                + " COUNT(*) AS record_count,"
                + " COUNT(DISTINCT trace_id) AS trace_count,"
                + " MIN(start_time_unix_nano) AS first_start,"
                + " MAX(observed_time_unix_nano) AS last_observed,"
                + " MIN(change_seq) AS first_revision,"
                + " MAX(change_seq) AS revision,"
                + " MAX(has_error) AS has_error,"
                + " MAX(CASE WHEN lifecycle = 'running' THEN 1 ELSE 0 END) AS running"
                + " FROM trajectory_current_records GROUP BY subject_id ORDER BY subject_id";
        try (Connection connection = open(db);
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("subject_id", rs.getString("subject_id"));
                item.put("display_name", rs.getString("display_name"));
                item.put("kind", rs.getString("kind"));
                item.put("parent_id", rs.getString("parent_id"));
                item.put("record_count", rs.getLong("record_count"));
                item.put("trace_count", rs.getLong("trace_count"));
                item.put("first_start_time_unix_nano", String.valueOf(rs.getLong("first_start")));
                item.put("last_observed_time_unix_nano",
                        String.valueOf(rs.getLong("last_observed")));
                item.put("first_revision", rs.getLong("first_revision"));
                item.put("revision", rs.getLong("revision"));
                item.put("has_error", rs.getInt("has_error") != 0);
                item.put("running", rs.getInt("running") != 0);
                items.add(item);
            }
        } catch (SQLException ex) {
            LOG.warn("Failed to list trajectory subjects for session {}: {}",
                    sessionId, ex.getMessage());
            return emptySubjects(sessionId);
        }
        Map<String, Object> response = emptySubjects(sessionId);
        response.put("items", items);
        response.put("watermark", watermark(sessionId));
        return response;
    }

    /**
     * Page the current records of one subject, including inline OTLP.
     *
     * @param sessionId session id
     * @param subjectId execution subject id
     * @param sinceRevision change-sequence lower bound (exclusive)
     * @param limit requested page size
     * @param detailMaxBytes budget limiting the raw projection of one response
     * @return response payload matching {@code GET .../records}
     */
    public Map<String, Object> subjectRecords(String sessionId, String subjectId,
                                              long sinceRevision, int limit,
                                              int detailMaxBytes) {
        int pageSize = Math.max(1, Math.min(limit, MAX_RECORDS_PAGE));
        Path db = TrajectoryPaths.sessionDatabase(dbRoot, sessionId);
        List<Map<String, Object>> records = new ArrayList<>();
        long revision = 0L;
        long projectedRawBytes = 0L;
        boolean hasMore = false;
        if (Files.exists(db)) {
            String sql = "SELECT * FROM trajectory_current_records"
                    + " WHERE COALESCE(execution_subject_id, 'main') = ? AND change_seq > ?"
                    + " ORDER BY change_seq LIMIT ?";
            try (Connection connection = open(db);
                    PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, subjectId);
                statement.setLong(2, sinceRevision);
                statement.setInt(3, pageSize + 1);
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        if (records.size() >= pageSize) {
                            hasMore = true;
                            break;
                        }
                        long changeSeq = rs.getLong("change_seq");
                        revision = Math.max(revision, changeSeq);
                        String rawJson = rs.getString("raw_json");
                        int rawSize = rs.getInt("raw_size_bytes");
                        Map<String, Object> record = detailRecord(rs, changeSeq, rawJson,
                                rawSize);
                        if (projectedRawBytes + rawSize <= detailMaxBytes) {
                            record.put("otlp", parseOrEmpty(rawJson));
                            projectedRawBytes += rawSize;
                        } else {
                            record.put("otlp", null);
                            record.put("projection_omitted", "record_too_large");
                        }
                        records.add(record);
                    }
                }
            } catch (SQLException ex) {
                LOG.warn("Failed to page trajectory records for session {}: {}",
                        sessionId, ex.getMessage());
            }
        }
        long watermark = watermark(sessionId);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("schema_version", 1);
        response.put("session_id", sessionId);
        response.put("subject_id", subjectId);
        response.put("revision", Math.max(revision, sinceRevision));
        response.put("reset", sinceRevision <= 0);
        response.put("records", records);
        response.put("has_more", hasMore);
        response.put("next_since_revision", hasMore ? revision : watermark);
        response.put("sequences", Map.of());
        response.put("blobs", Map.of());
        response.put("projected_raw_bytes", projectedRawBytes);
        response.put("max_projected_raw_bytes", detailMaxBytes);
        return response;
    }

    /**
     * Per-inference token usage aggregated from final inference records.
     *
     * @param sessionId session id
     * @return response payload matching {@code GET .../usage}
     */
    public Map<String, Object> usage(String sessionId) {
        Path db = TrajectoryPaths.sessionDatabase(dbRoot, sessionId);
        List<Map<String, Object>> items = new ArrayList<>();
        if (Files.exists(db)) {
            String sql = "SELECT trace_id, inference_id, execution_subject_id,"
                    + " start_time_unix_nano, usage_input_tokens, usage_output_tokens,"
                    + " usage_total_tokens, usage_cache_read_tokens, usage_reasoning_tokens"
                    + " FROM otlp_span_records WHERE record_kind = 'inference'"
                    + " AND inference_id IS NOT NULL ORDER BY change_seq";
            try (Connection connection = open(db);
                    Statement statement = connection.createStatement();
                    ResultSet rs = statement.executeQuery(sql)) {
                long cumulativeInput = 0L;
                long cumulativeOutput = 0L;
                long cumulativeTotal = 0L;
                while (rs.next()) {
                    long input = rs.getLong("usage_input_tokens");
                    long output = rs.getLong("usage_output_tokens");
                    long total = rs.getLong("usage_total_tokens");
                    cumulativeInput += input;
                    cumulativeOutput += output;
                    cumulativeTotal += total;
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("trace_id", rs.getString("trace_id"));
                    item.put("inference_id", rs.getString("inference_id"));
                    item.put("subject_id", TrajectoryStore.SubjectIds.MAIN
                            .equals(rs.getString("execution_subject_id"))
                            ? rs.getString("execution_subject_id")
                            : rs.getString("execution_subject_id"));
                    item.put("start_time_unix_nano",
                            String.valueOf(rs.getLong("start_time_unix_nano")));
                    item.put("usage", usageMap(rs.getLong("usage_input_tokens"),
                            rs.getLong("usage_output_tokens"), rs.getLong("usage_total_tokens"),
                            rs.getLong("usage_cache_read_tokens"),
                            rs.getLong("usage_reasoning_tokens")));
                    item.put("cumulative_usage", usageMap(cumulativeInput, cumulativeOutput,
                            cumulativeTotal, 0L, 0L));
                    items.add(item);
                }
            } catch (SQLException ex) {
                LOG.warn("Failed to read trajectory usage for session {}: {}",
                        sessionId, ex.getMessage());
            }
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("schema_version", 1);
        response.put("session_id", sessionId);
        response.put("store_epoch", storeEpoch(sessionId));
        response.put("scope", "session");
        response.put("items", items);
        return response;
    }

    /**
     * Page the stored streaming frames of one session.
     *
     * @param sessionId session id
     * @param sinceFrameSeq frame-sequence lower bound (exclusive)
     * @param limit requested page size
     * @return response payload matching {@code GET .../stream-frames}
     */
    public Map<String, Object> streamFrames(String sessionId, long sinceFrameSeq, int limit) {
        int pageSize = Math.max(1, Math.min(limit, MAX_FRAMES_PAGE));
        Path db = TrajectoryPaths.sessionDatabase(dbRoot, sessionId);
        List<Map<String, Object>> frames = new ArrayList<>();
        boolean hasMore = false;
        long lastFrameSeq = sinceFrameSeq;
        if (Files.exists(db)) {
            String sql = "SELECT * FROM trajectory_stream_frames WHERE frame_seq > ?"
                    + " ORDER BY frame_seq LIMIT ?";
            try (Connection connection = open(db);
                    PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setLong(1, sinceFrameSeq);
                statement.setInt(2, pageSize + 1);
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        if (frames.size() >= pageSize) {
                            hasMore = true;
                            break;
                        }
                        long frameSeq = rs.getLong("frame_seq");
                        lastFrameSeq = Math.max(lastFrameSeq, frameSeq);
                        Map<String, Object> frame = new LinkedHashMap<>();
                        frame.put("frame_seq", frameSeq);
                        frame.put("trace_id", rs.getString("trace_id"));
                        frame.put("span_id", rs.getString("span_id"));
                        frame.put("subject_id", rs.getString("subject_id"));
                        frame.put("sequence", rs.getLong("sequence"));
                        frame.put("kind", rs.getString("kind"));
                        frame.put("timestamp_unix_nano",
                                String.valueOf(rs.getLong("timestamp_unix_nano")));
                        String text = rs.getString("text");
                        if (text != null) {
                            frame.put("text", text);
                        }
                        String toolCallId = rs.getString("tool_call_id");
                        if (toolCallId != null) {
                            frame.put("tool_call_id", toolCallId);
                        }
                        String toolName = rs.getString("tool_name");
                        if (toolName != null) {
                            frame.put("tool_name", toolName);
                        }
                        String argumentsDelta = rs.getString("arguments_delta");
                        if (argumentsDelta != null) {
                            frame.put("arguments_delta", argumentsDelta);
                        }
                        frames.add(frame);
                    }
                }
            } catch (SQLException ex) {
                LOG.warn("Failed to read trajectory frames for session {}: {}",
                        sessionId, ex.getMessage());
            }
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("schema_version", 1);
        response.put("session_id", sessionId);
        response.put("frame_seq", watermark(sessionId));
        response.put("reset", sinceFrameSeq <= 0);
        response.put("frames", frames);
        response.put("has_more", hasMore);
        response.put("next_since_frame_seq", hasMore ? lastFrameSeq
                : watermark(sessionId));
        return response;
    }

    /**
     * Resolve the raw stored OTLP JSON of one span.
     *
     * @param sessionId session id
     * @param traceId trace id, 32 hex characters
     * @param spanId span id, 16 hex characters
     * @return the raw JSON text, or null when absent
     */
    public String rawRecord(String sessionId, String traceId, String spanId) {
        Path db = TrajectoryPaths.sessionDatabase(dbRoot, sessionId);
        if (!Files.exists(db)) {
            return null;
        }
        String sql = "SELECT raw_json FROM otlp_span_records WHERE trace_id = ? AND span_id = ?";
        try (Connection connection = open(db);
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, traceId);
            statement.setString(2, spanId);
            try (ResultSet rs = statement.executeQuery()) {
                if (rs.next()) {
                    return rs.getString(1);
                }
            }
        } catch (SQLException ex) {
            LOG.warn("Failed to read raw trajectory record {}/{}: {}",
                    traceId, spanId, ex.getMessage());
        }
        return null;
    }

    /**
     * Export the session archive in the given format.
     *
     * @param sessionId session id
     * @param format {@code otlp} or {@code addressed}
     * @return response payload matching {@code GET .../archive}
     */
    public Map<String, Object> exportArchive(String sessionId, String format) {
        Path db = TrajectoryPaths.sessionDatabase(dbRoot, sessionId);
        List<Map<String, Object>> records = new ArrayList<>();
        if (Files.exists(db)) {
            String sql = "SELECT * FROM otlp_span_records ORDER BY change_seq";
            try (Connection connection = open(db);
                    Statement statement = connection.createStatement();
                    ResultSet rs = statement.executeQuery(sql)) {
                while (rs.next()) {
                    String rawJson = rs.getString("raw_json");
                    Map<String, Object> record = new LinkedHashMap<>();
                    record.put("record_id", rs.getString("trace_id") + ":"
                            + rs.getString("span_id"));
                    record.put("record_revision", rs.getLong("record_revision"));
                    record.put("lifecycle", "final");
                    record.put("operation", "upsert");
                    record.put("change_seq", String.valueOf(rs.getLong("change_seq")));
                    record.put("observed_time_unix_nano",
                            String.valueOf(rs.getLong("observed_time_unix_nano")));
                    record.put("trace_id", rs.getString("trace_id"));
                    record.put("span_id", rs.getString("span_id"));
                    record.put("agent_mode", rs.getString("agent_mode"));
                    record.put("raw_json_base64", Base64.getEncoder()
                            .encodeToString(rawJson.getBytes(
                                    java.nio.charset.StandardCharsets.UTF_8)));
                    record.put("raw_valid", true);
                    record.put("otlp", parseOrEmpty(rawJson));
                    records.add(record);
                }
            } catch (SQLException ex) {
                LOG.warn("Failed to export trajectory archive for session {}: {}",
                        sessionId, ex.getMessage());
            }
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("format", "openjiuwen.trajectory.archive");
        response.put("archive_version", 2);
        response.put("session_id", sessionId);
        response.put("store_epoch", storeEpoch(sessionId));
        response.put("revision", String.valueOf(watermark(sessionId)));
        response.put("exported_at", Instant.now().toString());
        response.put("content_addressed", true);
        response.put("sequences", Map.of());
        response.put("blobs", Map.of());
        response.put("records", records);
        return response;
    }

    /**
     * Resolve content-addressed sequence chains; the inline profile stores no
     * chains, so unknown hashes return empty maps.
     *
     * @param sessionId session id
     * @return response payload matching {@code GET .../sequences}
     */
    public Map<String, Object> resolveSequences(String sessionId) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("schema_version", 1);
        response.put("session_id", sessionId);
        response.put("sequences", Map.of());
        response.put("blobs", Map.of());
        return response;
    }

    private Map<String, Object> emptySubjects(String sessionId) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("schema_version", 1);
        response.put("session_id", sessionId);
        response.put("items", new ArrayList<>());
        response.put("watermark", 0L);
        response.put("store_epoch", storeEpoch(sessionId));
        return response;
    }

    private long watermark(String sessionId) {
        Path db = TrajectoryPaths.sessionDatabase(dbRoot, sessionId);
        if (!Files.exists(db)) {
            return 0L;
        }
        try (Connection connection = open(db);
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT COALESCE(MAX(change_seq), 0) FROM trajectory_current_records")) {
            return rs.next() ? rs.getLong(1) : 0L;
        } catch (SQLException ex) {
            return 0L;
        }
    }

    private String storeEpoch(String sessionId) {
        Path db = TrajectoryPaths.sessionDatabase(dbRoot, sessionId);
        if (!Files.exists(db)) {
            return EMPTY_STORE_EPOCH;
        }
        try (Connection connection = open(db);
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT value FROM trajectory_store_state WHERE key = 'store_epoch'")) {
            return rs.next() && rs.getString(1) != null && !rs.getString(1).isBlank()
                    ? rs.getString(1) : EMPTY_STORE_EPOCH;
        } catch (SQLException ex) {
            return EMPTY_STORE_EPOCH;
        }
    }

    private Map<String, Object> detailRecord(ResultSet rs, long changeSeq, String rawJson,
                                             int rawSize) throws SQLException {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("ingest_seq", changeSeq);
        record.put("change_seq", changeSeq);
        record.put("record_id", rs.getString("record_id"));
        record.put("trace_id", rs.getString("trace_id"));
        record.put("span_id", rs.getString("span_id"));
        record.put("record_revision", rs.getLong("record_revision"));
        record.put("lifecycle", rs.getString("lifecycle"));
        record.put("operation", "upsert");
        record.put("observed_time_unix_nano",
                String.valueOf(rs.getLong("observed_time_unix_nano")));
        record.put("raw_size_bytes", rawSize);
        record.put("raw_valid", rawJson != null && !rawJson.isEmpty());
        return record;
    }

    private Map<String, Object> usageMap(long input, long output, long total, long cacheRead,
                                         long reasoning) {
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("input", input);
        usage.put("output", output);
        usage.put("total", total);
        if (cacheRead > 0L) {
            usage.put("cacheRead", cacheRead);
        }
        if (reasoning > 0L) {
            usage.put("reasoning", reasoning);
        }
        return usage;
    }

    private Object parseOrEmpty(String rawJson) {
        try {
            return Json.MAPPER.readValue(rawJson, Object.class);
        } catch (IOException ex) {
            LOG.warn("Failed to parse stored OTLP payload: {}", ex.getMessage());
            return null;
        }
    }

    private static Connection open(Path db) throws SQLException {
        Connection connection = DriverManager.getConnection("jdbc:sqlite:"
                + db.toAbsolutePath());
        try (Statement statement = connection.createStatement()) {
            statement.execute("PRAGMA busy_timeout=5000");
            statement.execute("PRAGMA query_only=ON");
        }
        return connection;
    }
}
