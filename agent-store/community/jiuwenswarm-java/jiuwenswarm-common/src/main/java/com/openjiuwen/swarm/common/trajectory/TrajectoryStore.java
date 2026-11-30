/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.trajectory;

import com.fasterxml.jackson.databind.JsonNode;
import com.openjiuwen.extensions.trajectory.OtlpSpanRecord;
import com.openjiuwen.extensions.trajectory.OtlpSpanSnapshotRecord;
import com.openjiuwen.extensions.trajectory.StreamFrameRecord;
import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.SwarmException;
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
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Per-session SQLite persistence of trajectory records.
 *
 * <p>Mirrors the Python swarm trajectory store: final span records form the
 * archive, current records track the latest state per span (including running
 * snapshots), and stream frames append in sequence order. Records parse their
 * OTLP JSON once on write to project start time, inference id and token usage
 * into indexed columns so the read side stays parse-free.</p>
 *
 * <p>The AgentServer process owns the writer connection; the Gateway process
 * reads the same files through {@link TrajectoryReader}. WAL journaling keeps
 * cross-process access safe.</p>
 *
 * @since 0.2.5
 */
public final class TrajectoryStore implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(TrajectoryStore.class);

    private static final String SCHEMA_SQL = """
            CREATE TABLE IF NOT EXISTS otlp_span_records (
                trace_id TEXT NOT NULL,
                span_id TEXT NOT NULL,
                parent_span_id TEXT,
                session_id TEXT,
                request_id TEXT,
                run_id TEXT,
                agent_mode TEXT,
                execution_subject_id TEXT,
                execution_subject_display_name TEXT,
                execution_subject_kind TEXT,
                execution_subject_parent_id TEXT,
                execution_subject_session_id TEXT,
                record_kind TEXT,
                record_revision INTEGER NOT NULL DEFAULT 0,
                schema_version TEXT,
                has_error INTEGER NOT NULL DEFAULT 0,
                start_time_unix_nano INTEGER NOT NULL DEFAULT 0,
                observed_time_unix_nano INTEGER NOT NULL DEFAULT 0,
                inference_id TEXT,
                usage_input_tokens INTEGER,
                usage_output_tokens INTEGER,
                usage_total_tokens INTEGER,
                usage_cache_read_tokens INTEGER,
                usage_reasoning_tokens INTEGER,
                raw_json TEXT NOT NULL,
                raw_size_bytes INTEGER NOT NULL DEFAULT 0,
                change_seq INTEGER NOT NULL DEFAULT 0,
                UNIQUE(trace_id, span_id)
            );
            CREATE INDEX IF NOT EXISTS idx_span_records_subject
                ON otlp_span_records(execution_subject_id, change_seq);
            CREATE TABLE IF NOT EXISTS trajectory_current_records (
                record_id TEXT PRIMARY KEY,
                trace_id TEXT NOT NULL,
                span_id TEXT NOT NULL,
                parent_span_id TEXT,
                session_id TEXT,
                request_id TEXT,
                run_id TEXT,
                agent_mode TEXT,
                execution_subject_id TEXT,
                execution_subject_display_name TEXT,
                execution_subject_kind TEXT,
                execution_subject_parent_id TEXT,
                execution_subject_session_id TEXT,
                record_kind TEXT,
                record_revision INTEGER NOT NULL DEFAULT 0,
                schema_version TEXT,
                lifecycle TEXT NOT NULL,
                has_error INTEGER NOT NULL DEFAULT 0,
                start_time_unix_nano INTEGER NOT NULL DEFAULT 0,
                observed_time_unix_nano INTEGER NOT NULL DEFAULT 0,
                inference_id TEXT,
                usage_input_tokens INTEGER,
                usage_output_tokens INTEGER,
                usage_total_tokens INTEGER,
                usage_cache_read_tokens INTEGER,
                usage_reasoning_tokens INTEGER,
                raw_json TEXT NOT NULL,
                raw_size_bytes INTEGER NOT NULL DEFAULT 0,
                change_seq INTEGER NOT NULL DEFAULT 0
            );
            CREATE INDEX IF NOT EXISTS idx_current_subject
                ON trajectory_current_records(execution_subject_id, change_seq);
            CREATE TABLE IF NOT EXISTS trajectory_stream_frames (
                frame_seq INTEGER PRIMARY KEY AUTOINCREMENT,
                trace_id TEXT NOT NULL,
                span_id TEXT NOT NULL,
                subject_id TEXT,
                sequence INTEGER NOT NULL,
                kind TEXT NOT NULL,
                timestamp_unix_nano INTEGER NOT NULL,
                text TEXT,
                tool_call_id TEXT,
                tool_name TEXT,
                arguments_delta TEXT
            );
            CREATE INDEX IF NOT EXISTS idx_frames_span
                ON trajectory_stream_frames(trace_id, span_id, sequence);
            CREATE TABLE IF NOT EXISTS trajectory_turn_state (
                session_id TEXT PRIMARY KEY,
                turn_id TEXT NOT NULL,
                turn_number INTEGER NOT NULL,
                request_number INTEGER NOT NULL
            );
            CREATE TABLE IF NOT EXISTS trajectory_store_state (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            );
            """;

    private final Path databaseFile;
    private final String sessionId;
    private final String storeEpoch;
    private final Object writeLock = new Object();
    private Connection connection;
    private volatile boolean closed;

    private TrajectoryStore(Path databaseFile, String sessionId, String storeEpoch,
                            Connection connection) {
        this.databaseFile = databaseFile;
        this.sessionId = sessionId;
        this.storeEpoch = storeEpoch;
        this.connection = connection;
    }

    /**
     * Open (creating if needed) the trajectory store of one session.
     *
     * @param sessionId session id owning the store
     * @param dbRoot trajectory database root directory
     * @return the opened store
     */
    public static TrajectoryStore open(String sessionId, Path dbRoot) {
        Path databaseFile = TrajectoryPaths.sessionDatabase(dbRoot, sessionId);
        try {
            Files.createDirectories(databaseFile.getParent());
            Connection connection = DriverManager.getConnection(
                    "jdbc:sqlite:" + databaseFile.toAbsolutePath());
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA journal_mode=WAL");
                statement.execute("PRAGMA synchronous=NORMAL");
                statement.execute("PRAGMA busy_timeout=5000");
                statement.executeUpdate(SCHEMA_SQL);
            }
            connection.setAutoCommit(false);
            String storeEpoch = readOrCreateState(connection, "store_epoch",
                    () -> UUID.randomUUID().toString());
            return new TrajectoryStore(databaseFile, sessionId, storeEpoch, connection);
        } catch (SQLException | IOException ex) {
            throw new SwarmException("Failed to open trajectory store for session "
                    + sessionId, ex);
        }
    }

    /**
     * The session id owning this store.
     *
     * @return session id
     */
    public String sessionId() {
        return sessionId;
    }

    /**
     * The store epoch guarding browser-side rebuilds.
     *
     * @return epoch string, never null
     */
    public String storeEpoch() {
        return storeEpoch;
    }

    /**
     * The SQLite file backing this store.
     *
     * @return database file path
     */
    public Path databaseFile() {
        return databaseFile;
    }

    /**
     * Insert or replace a final span record and advance the mutation
     * watermark.
     *
     * @param record the final record
     * @return the commit watermark emitted after the write
     */
    public TrajectoryCommit upsertFinal(OtlpSpanRecord record) {
        synchronized (writeLock) {
            long changeSeq = nextChangeSeqLocked();
            ProjectedOTLP projection = ProjectedOTLP.of(record.otlpJson());
            try {
                try (PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO otlp_span_records(trace_id, span_id, parent_span_id,"
                                + " session_id, request_id, run_id, agent_mode,"
                                + " execution_subject_id, execution_subject_display_name,"
                                + " execution_subject_kind, execution_subject_parent_id,"
                                + " execution_subject_session_id, record_kind, record_revision,"
                                + " schema_version, has_error, start_time_unix_nano,"
                                + " observed_time_unix_nano, inference_id, usage_input_tokens,"
                                + " usage_output_tokens, usage_total_tokens,"
                                + " usage_cache_read_tokens, usage_reasoning_tokens, raw_json,"
                                + " raw_size_bytes, change_seq) VALUES"
                                + " (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)"
                                + " ON CONFLICT(trace_id, span_id) DO UPDATE SET"
                                + " parent_span_id=excluded.parent_span_id,"
                                + " record_revision=excluded.record_revision,"
                                + " has_error=excluded.has_error,"
                                + " observed_time_unix_nano=excluded.observed_time_unix_nano,"
                                + " raw_json=excluded.raw_json,"
                                + " raw_size_bytes=excluded.raw_size_bytes,"
                                + " change_seq=excluded.change_seq")) {
                    statement.setString(1, record.traceId());
                    statement.setString(2, record.spanId());
                    statement.setString(3, record.parentSpanId());
                    statement.setString(4, sessionId);
                    statement.setString(5, record.requestId());
                    statement.setString(6, record.runId());
                    statement.setString(7, record.agentMode());
                    statement.setString(8, record.executionSubjectId());
                    statement.setString(9, record.executionSubjectDisplayName());
                    statement.setString(10, record.executionSubjectKind());
                    statement.setString(11, record.executionSubjectParentId());
                    statement.setString(12, record.executionSubjectSessionId());
                    statement.setString(13, record.recordKind());
                    statement.setLong(14, record.recordRevision());
                    statement.setString(15, record.schemaVersion());
                    statement.setInt(16, record.hasError() ? 1 : 0);
                    statement.setLong(17, projection.startTimeUnixNano());
                    statement.setLong(18, record.observedTimeUnixNano());
                    statement.setString(19, projection.inferenceId());
                    statement.setObject(20, projection.inputTokens());
                    statement.setObject(21, projection.outputTokens());
                    statement.setObject(22, projection.totalTokens());
                    statement.setObject(23, projection.cacheReadTokens());
                    statement.setObject(24, projection.reasoningTokens());
                    statement.setString(25, record.otlpJson());
                    statement.setInt(26, record.otlpJson().length());
                    statement.setLong(27, changeSeq);
                    statement.executeUpdate();
                }
                upsertCurrentLocked(record.traceId(), record.spanId(), record.parentSpanId(),
                        record, "final", projection, changeSeq);
                connection.commit();
            } catch (SQLException ex) {
                rollbackQuietly();
                throw new SwarmException("Failed to persist final trajectory record "
                        + record.recordId(), ex);
            }
            return new TrajectoryCommit(sessionId, record.traceId(), changeSeq,
                    maxFrameSeqLocked(), storeEpoch, "final");
        }
    }

    /**
     * Insert or replace a running-span snapshot and advance the mutation
     * watermark.
     *
     * @param record the running snapshot record
     * @return the commit watermark emitted after the write
     */
    public TrajectoryCommit upsertSnapshot(OtlpSpanSnapshotRecord record) {
        synchronized (writeLock) {
            long changeSeq = nextChangeSeqLocked();
            ProjectedOTLP projection = ProjectedOTLP.of(record.otlpJson());
            try {
                upsertCurrentLocked(record.traceId(), record.spanId(), record.parentSpanId(),
                        record, "running", projection, changeSeq);
                connection.commit();
            } catch (SQLException ex) {
                rollbackQuietly();
                throw new SwarmException("Failed to persist trajectory snapshot "
                        + record.recordId(), ex);
            }
            return new TrajectoryCommit(sessionId, record.traceId(), changeSeq,
                    maxFrameSeqLocked(), storeEpoch, "running");
        }
    }

    /**
     * Append one streaming frame.
     *
     * @param frame the streaming frame record
     * @return the commit watermark emitted after the write
     */
    public TrajectoryCommit appendFrame(StreamFrameRecord frame) {
        synchronized (writeLock) {
            try {
                try (PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO trajectory_stream_frames(trace_id, span_id, subject_id,"
                                + " sequence, kind, timestamp_unix_nano, text, tool_call_id,"
                                + " tool_name, arguments_delta) VALUES (?,?,?,?,?,?,?,?,?,?)")) {
                    statement.setString(1, frame.traceId());
                    statement.setString(2, frame.spanId());
                    statement.setString(3, frame.subjectId());
                    statement.setLong(4, frame.sequence());
                    statement.setString(5, frame.kind());
                    statement.setLong(6, frame.timestampUnixNano());
                    statement.setString(7, frame.text());
                    statement.setString(8, frame.toolCallId());
                    statement.setString(9, frame.toolName());
                    statement.setString(10, frame.argumentsDelta());
                    statement.executeUpdate();
                }
                connection.commit();
            } catch (SQLException ex) {
                rollbackQuietly();
                throw new SwarmException("Failed to persist trajectory frame", ex);
            }
            return new TrajectoryCommit(sessionId, frame.traceId(), maxChangeSeqLocked(),
                    maxFrameSeqLocked(), storeEpoch, "running");
        }
    }

    /**
     * Allocate the next ReAct turn for the session.
     *
     * <p>Every swarm chat request opens one displayed turn; the counter
     * persists across restarts inside the session database.</p>
     *
     * @return the resolved turn id and number
     */
    public TurnAllocation nextTurn() {
        synchronized (writeLock) {
            long previous = 0L;
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT turn_number FROM trajectory_turn_state WHERE session_id = ?")) {
                statement.setString(1, sessionId);
                try (ResultSet rs = statement.executeQuery()) {
                    if (rs.next()) {
                        previous = rs.getLong(1);
                    }
                }
                long turnNumber = previous + 1L;
                String turnId = UUID.randomUUID().toString();
                long requestNumber = requestNumberLocked() + 1L;
                try (PreparedStatement upsert = connection.prepareStatement(
                        "INSERT INTO trajectory_turn_state(session_id, turn_id, turn_number,"
                                + " request_number) VALUES (?,?,?,?)"
                                + " ON CONFLICT(session_id) DO UPDATE SET turn_id=excluded.turn_id,"
                                + " turn_number=excluded.turn_number,"
                                + " request_number=excluded.request_number")) {
                    upsert.setString(1, sessionId);
                    upsert.setString(2, turnId);
                    upsert.setLong(3, turnNumber);
                    upsert.setLong(4, requestNumber);
                    upsert.executeUpdate();
                }
                connection.commit();
                return new TurnAllocation(turnId, turnNumber, requestNumber);
            } catch (SQLException ex) {
                rollbackQuietly();
                throw new SwarmException("Failed to allocate trajectory turn for session "
                        + sessionId, ex);
            }
        }
    }

    /**
     * Whether any trajectory data exists for the session.
     *
     * @return true when at least one current record is stored
     */
    public boolean hasData() {
        synchronized (writeLock) {
            try (Statement statement = connection.createStatement();
                    ResultSet rs = statement.executeQuery(
                            "SELECT COUNT(*) FROM trajectory_current_records")) {
                return rs.next() && rs.getLong(1) > 0L;
            } catch (SQLException ex) {
                return false;
            }
        }
    }

    /**
     * Delete every stored row (used when a session is deleted).
     */
    public void clear() {
        synchronized (writeLock) {
            try (Statement statement = connection.createStatement()) {
                statement.executeUpdate("DELETE FROM otlp_span_records");
                statement.executeUpdate("DELETE FROM trajectory_current_records");
                statement.executeUpdate("DELETE FROM trajectory_stream_frames");
                connection.commit();
            } catch (SQLException ex) {
                rollbackQuietly();
                LOG.warn("Failed to clear trajectory store for session {}: {}",
                        sessionId, ex.getMessage());
            }
        }
    }

    @Override
    public void close() {
        synchronized (writeLock) {
            if (closed) {
                return;
            }
            closed = true;
            try {
                if (connection != null) {
                    connection.close();
                }
            } catch (SQLException ex) {
                LOG.warn("Failed to close trajectory store for session {}: {}",
                        sessionId, ex.getMessage());
            }
        }
    }

    /**
     * Open a short-lived reader connection against this session database.
     *
     * @return a fresh connection; the caller closes it
     * @throws SQLException when the driver fails to open the file
     */
    Connection readerConnection() throws SQLException {
        Connection reader = DriverManager.getConnection(
                "jdbc:sqlite:" + databaseFile.toAbsolutePath());
        try (Statement statement = reader.createStatement()) {
            statement.execute("PRAGMA busy_timeout=5000");
        }
        return reader;
    }

    private void upsertCurrentLocked(String traceId, String spanId, String parentSpanId,
                                     Object record, String lifecycle, ProjectedOTLP projection,
                                     long changeSeq) throws SQLException {
        String requestId;
        String runId;
        String agentMode;
        String subjectId;
        String subjectDisplayName;
        String subjectKind;
        String subjectParentId;
        String subjectSessionId;
        String recordKind;
        String schemaVersion;
        boolean hasError;
        long observedTime;
        if (record instanceof OtlpSpanRecord finalRecord) {
            requestId = finalRecord.requestId();
            runId = finalRecord.runId();
            agentMode = finalRecord.agentMode();
            subjectId = finalRecord.executionSubjectId();
            subjectDisplayName = finalRecord.executionSubjectDisplayName();
            subjectKind = finalRecord.executionSubjectKind();
            subjectParentId = finalRecord.executionSubjectParentId();
            subjectSessionId = finalRecord.executionSubjectSessionId();
            recordKind = finalRecord.recordKind();
            schemaVersion = finalRecord.schemaVersion();
            hasError = finalRecord.hasError();
            observedTime = finalRecord.observedTimeUnixNano();
        } else if (record instanceof OtlpSpanSnapshotRecord snapshot) {
            requestId = snapshot.requestId();
            runId = snapshot.runId();
            agentMode = snapshot.agentMode();
            subjectId = snapshot.executionSubjectId();
            subjectDisplayName = snapshot.executionSubjectDisplayName();
            subjectKind = snapshot.executionSubjectKind();
            subjectParentId = snapshot.executionSubjectParentId();
            subjectSessionId = snapshot.executionSubjectSessionId();
            recordKind = snapshot.recordKind();
            schemaVersion = snapshot.schemaVersion();
            hasError = false;
            observedTime = snapshot.observedTimeUnixNano();
        } else {
            throw new IllegalArgumentException("Unsupported current record: " + record);
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO trajectory_current_records(record_id, trace_id, span_id,"
                        + " parent_span_id, session_id, request_id, run_id, agent_mode,"
                        + " execution_subject_id, execution_subject_display_name,"
                        + " execution_subject_kind, execution_subject_parent_id,"
                        + " execution_subject_session_id, record_kind, record_revision,"
                        + " schema_version, lifecycle, has_error, start_time_unix_nano,"
                        + " observed_time_unix_nano, inference_id, usage_input_tokens,"
                        + " usage_output_tokens, usage_total_tokens, usage_cache_read_tokens,"
                        + " usage_reasoning_tokens, raw_json, raw_size_bytes, change_seq)"
                        + " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)"
                        + " ON CONFLICT(record_id) DO UPDATE SET"
                        + " parent_span_id=excluded.parent_span_id,"
                        + " record_revision=excluded.record_revision,"
                        + " lifecycle=excluded.lifecycle,"
                        + " has_error=excluded.has_error,"
                        + " observed_time_unix_nano=excluded.observed_time_unix_nano,"
                        + " raw_json=excluded.raw_json,"
                        + " raw_size_bytes=excluded.raw_size_bytes,"
                        + " change_seq=excluded.change_seq")) {
            statement.setString(1, traceId + ":" + spanId);
            statement.setString(2, traceId);
            statement.setString(3, spanId);
            statement.setString(4, parentSpanId);
            statement.setString(5, sessionId);
            statement.setString(6, requestId);
            statement.setString(7, runId);
            statement.setString(8, agentMode);
            statement.setString(9, subjectId);
            statement.setString(10, subjectDisplayName);
            statement.setString(11, subjectKind);
            statement.setString(12, subjectParentId);
            statement.setString(13, subjectSessionId);
            statement.setString(14, recordKind);
            statement.setLong(15, recordRevision(record));
            statement.setString(16, schemaVersion);
            statement.setString(17, lifecycle);
            statement.setInt(18, hasError ? 1 : 0);
            statement.setLong(19, projection.startTimeUnixNano());
            statement.setLong(20, observedTime);
            statement.setString(21, projection.inferenceId());
            statement.setObject(22, projection.inputTokens());
            statement.setObject(23, projection.outputTokens());
            statement.setObject(24, projection.totalTokens());
            statement.setObject(25, projection.cacheReadTokens());
            statement.setObject(26, projection.reasoningTokens());
            statement.setString(27, record instanceof OtlpSpanRecord finalRecord
                    ? finalRecord.otlpJson() : ((OtlpSpanSnapshotRecord) record).otlpJson());
            statement.setInt(28, rawSize(record));
            statement.setLong(29, changeSeq);
            statement.executeUpdate();
        }
    }

    private static long recordRevision(Object record) {
        if (record instanceof OtlpSpanRecord finalRecord) {
            return finalRecord.recordRevision();
        }
        if (record instanceof OtlpSpanSnapshotRecord snapshot) {
            return snapshot.recordRevision();
        }
        return 0L;
    }

    private static int rawSize(Object record) {
        String rawJson = record instanceof OtlpSpanRecord finalRecord
                ? finalRecord.otlpJson() : ((OtlpSpanSnapshotRecord) record).otlpJson();
        return rawJson.length();
    }

    private String readStateLocked(String key) {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT value FROM trajectory_store_state WHERE key = ?")) {
            statement.setString(1, key);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        } catch (SQLException ex) {
            return null;
        }
    }

    private static String readOrCreateState(Connection connection, String key,
                                            Supplier<String> supplier) {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT value FROM trajectory_store_state WHERE key = ?")) {
            statement.setString(1, key);
            try (ResultSet rs = statement.executeQuery()) {
                if (rs.next()) {
                    return rs.getString(1);
                }
            }
        } catch (SQLException ex) {
            LOG.warn("Failed to read trajectory state {}: {}", key, ex.getMessage());
        }
        String value = supplier.get();
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT OR REPLACE INTO trajectory_store_state(key, value) VALUES (?,?)")) {
            statement.setString(1, key);
            statement.setString(2, value);
            statement.executeUpdate();
            connection.commit();
        } catch (SQLException ex) {
            LOG.warn("Failed to persist trajectory state {}: {}", key, ex.getMessage());
        }
        return value;
    }

    private long nextChangeSeqLocked() {
        long current = maxChangeSeqLocked();
        long next = current + 1L;
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT OR REPLACE INTO trajectory_store_state(key, value) VALUES"
                        + " ('max_change_seq', ?)")) {
            statement.setString(1, String.valueOf(next));
            statement.executeUpdate();
        } catch (SQLException ex) {
            LOG.warn("Failed to advance trajectory change sequence: {}", ex.getMessage());
        }
        return next;
    }

    private long maxChangeSeqLocked() {
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT COALESCE(MAX(change_seq), 0) FROM trajectory_current_records")) {
            return rs.next() ? rs.getLong(1) : 0L;
        } catch (SQLException ex) {
            return 0L;
        }
    }

    private long maxFrameSeqLocked() {
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT COALESCE(MAX(frame_seq), 0) FROM trajectory_stream_frames")) {
            return rs.next() ? rs.getLong(1) : 0L;
        } catch (SQLException ex) {
            return 0L;
        }
    }

    private long requestNumberLocked() {
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(
                        "SELECT COALESCE(MAX(request_number), 0) FROM trajectory_turn_state")) {
            return rs.next() ? rs.getLong(1) : 0L;
        } catch (SQLException ex) {
            return 0L;
        }
    }

    private void rollbackQuietly() {
        try {
            connection.rollback();
        } catch (SQLException ex) {
            LOG.debug("trajectory store rollback failed: {}", ex.getMessage());
        }
    }

    /**
     * Turn identity allocated for one swarm request.
     *
     * @param turnId stable ReAct turn id
     * @param turnNumber human-visible turn number
     * @param requestNumber monotonic request number within the session
     * @since 0.2.5
     */
    public record TurnAllocation(String turnId, long turnNumber, long requestNumber) {
    }

    /**
     * Fields projected from one record's OTLP JSON at write time.
     *
     * @param startTimeUnixNano span start time in Unix nanoseconds
     * @param inferenceId {@code openjiuwen.inference.id} when present
     * @param inputTokens prompt token usage when present
     * @param outputTokens completion token usage when present
     * @param totalTokens total token usage when present
     * @param cacheReadTokens cache-read token usage when present
     * @param reasoningTokens reasoning token usage when present
     * @since 0.2.5
     */
    record ProjectedOTLP(long startTimeUnixNano, String inferenceId, Integer inputTokens,
                         Integer outputTokens, Integer totalTokens, Integer cacheReadTokens,
                         Integer reasoningTokens) {

        private static final String ATTR_INFERENCE_ID = "openjiuwen.inference.id";
        private static final String ATTR_INPUT_TOKENS = "gen_ai.usage.input_tokens";
        private static final String ATTR_OUTPUT_TOKENS = "gen_ai.usage.output_tokens";
        private static final String ATTR_TOTAL_TOKENS = "gen_ai.usage.total_tokens";
        private static final String ATTR_CACHE_READ_TOKENS = "gen_ai.usage.cache_read.input_tokens";
        private static final String ATTR_REASONING_TOKENS = "gen_ai.usage.reasoning.output_tokens";

        static ProjectedOTLP of(String otlpJson) {
            long startTime = 0L;
            String inferenceId = null;
            Integer inputTokens = null;
            Integer outputTokens = null;
            Integer totalTokens = null;
            Integer cacheReadTokens = null;
            Integer reasoningTokens = null;
            try {
                JsonNode root = Json.MAPPER.readTree(otlpJson);
                JsonNode span = root.at("/resourceSpans/0/scopeSpans/0/spans/0");
                if (span.isMissingNode()) {
                    return new ProjectedOTLP(0L, null, null, null, null, null, null);
                }
                startTime = parseNano(span.path("startTimeUnixNano").asText(null));
                for (JsonNode attribute : span.path("attributes")) {
                    String key = attribute.path("key").asText();
                    JsonNode value = attribute.path("value");
                    switch (key) {
                        case ATTR_INFERENCE_ID ->
                                inferenceId = value.path("stringValue").asText(null);
                        case ATTR_INPUT_TOKENS -> inputTokens = intValue(value);
                        case ATTR_OUTPUT_TOKENS -> outputTokens = intValue(value);
                        case ATTR_TOTAL_TOKENS -> totalTokens = intValue(value);
                        case ATTR_CACHE_READ_TOKENS -> cacheReadTokens = intValue(value);
                        case ATTR_REASONING_TOKENS -> reasoningTokens = intValue(value);
                        default -> {
                        }
                    }
                }
            } catch (IOException ex) {
                LOG.warn("Failed to project trajectory OTLP payload: {}", ex.getMessage());
            }
            return new ProjectedOTLP(startTime, inferenceId, inputTokens, outputTokens,
                    totalTokens, cacheReadTokens, reasoningTokens);
        }

        private static long parseNano(String raw) {
            if (raw == null) {
                return 0L;
            }
            try {
                return Long.parseLong(raw);
            } catch (NumberFormatException ex) {
                return 0L;
            }
        }

        private static Integer intValue(JsonNode value) {
            JsonNode intValue = value.path("intValue");
            if (intValue.isMissingNode()) {
                return null;
            }
            try {
                return Integer.parseInt(intValue.asText());
            } catch (NumberFormatException ex) {
                return null;
            }
        }
    }

    /**
     * Reserved subject ids used by the single-agent surface.
     *
     * @since 0.2.5
     */
    public static final class SubjectIds {

        /** Subject id of the single-agent surface. */
        public static final String MAIN = "main";

        /** Subject kind of the single-agent surface. */
        public static final String MAIN_AGENT_KIND = "main_agent";

        private SubjectIds() {
        }
    }
}
