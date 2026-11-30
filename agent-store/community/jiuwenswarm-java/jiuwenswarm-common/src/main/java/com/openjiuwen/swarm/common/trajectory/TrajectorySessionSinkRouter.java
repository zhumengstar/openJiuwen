/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.trajectory;

import com.openjiuwen.extensions.trajectory.OtlpSpanRecord;
import com.openjiuwen.extensions.trajectory.OtlpSpanSnapshotRecord;
import com.openjiuwen.extensions.trajectory.SpanRecordProcessor;
import com.openjiuwen.extensions.trajectory.StreamFrameRecord;
import com.openjiuwen.extensions.trajectory.TrajectoryObservability;
import com.openjiuwen.extensions.trajectory.TrajectoryRecordConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Routes trajectory records by session into per-session sinks and owns the
 * lifecycle of the sink pool.
 *
 * <p>Mirrors the Python {@code TrajectorySessionSinkRouter}: the router is the
 * single consumer registered on the Agent Core span processor; records whose
 * execution-subject session does not match the owning session are rejected so
 * sub-agent output stays inside its chat partition. Stream frames carry no
 * session id, so the router learns {@code traceId -> sessionId} from the
 * snapshots and finals seen earlier on the same trace.</p>
 *
 * @since 0.2.5
 */
public final class TrajectorySessionSinkRouter implements TrajectoryRecordConsumer,
        AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(TrajectorySessionSinkRouter.class);

    private final TrajectorySettings settings;
    private final Path dbRoot;
    private volatile Consumer<TrajectoryCommit> commitListener;
    private final Map<String, TrajectorySessionSink> sinks = new ConcurrentHashMap<>();
    private final Map<String, String> traceSessions = new ConcurrentHashMap<>();
    private final Map<String, String> traceSubjects = new ConcurrentHashMap<>();

    /**
     * Create a router writing below the given database root.
     *
     * @param settings trajectory settings
     * @param dbRoot resolved database root directory
     * @param commitListener commit callback used for WS hints, may be null
     */
    public TrajectorySessionSinkRouter(TrajectorySettings settings, Path dbRoot,
                                       Consumer<TrajectoryCommit> commitListener) {
        this.settings = settings;
        this.dbRoot = dbRoot;
        this.commitListener = commitListener;
    }

    /**
     * Register this router on the active Agent Core span processor.
     */
    public void attachToCoreProcessor() {
        if (!TrajectoryObservability.isAvailable()) {
            LOG.warn("Trajectory router cannot attach: observability runtime is disabled");
            return;
        }
        SpanRecordProcessor processor = TrajectoryObservability.active()
                .getSpanRecordProcessor();
        processor.registerConsumer(this);
    }

    /**
     * Set the commit listener fired after every persisted batch.
     *
     * @param listener commit callback, may be null to detach
     */
    public void setCommitListener(Consumer<TrajectoryCommit> listener) {
        this.commitListener = listener;
    }

    @Override
    public void consume(OtlpSpanRecord record) {
        String sessionId = resolveSession(record.sessionId(),
                record.executionSubjectSessionId());
        if (sessionId == null) {
            return;
        }
        traceSessions.put(record.traceId(), sessionId);
        traceSubjects.put(record.traceId(), normalizedSubject(record.executionSubjectId()));
        sink(sessionId).enqueueFinal(record);
    }

    @Override
    public void consumeSnapshot(OtlpSpanSnapshotRecord record) {
        String sessionId = resolveSession(record.sessionId(),
                record.executionSubjectSessionId());
        if (sessionId == null) {
            return;
        }
        traceSessions.put(record.traceId(), sessionId);
        traceSubjects.put(record.traceId(), normalizedSubject(record.executionSubjectId()));
        sink(sessionId).enqueueSnapshot(record);
    }

    @Override
    public void consumeStreamFrame(StreamFrameRecord frame) {
        String sessionId = traceSessions.get(frame.traceId());
        if (sessionId == null) {
            LOG.debug("Dropping stream frame of unknown trace {}", frame.traceId());
            return;
        }
        String subjectId = frame.subjectId() != null
                ? frame.subjectId() : traceSubjects.get(frame.traceId());
        sink(sessionId).enqueueFrame(new StreamFrameRecord(frame.traceId(), frame.spanId(),
                subjectId, frame.sequence(), frame.kind(), frame.timestampUnixNano(),
                frame.text(), frame.toolCallId(), frame.toolName(), frame.argumentsDelta()));
    }

    /**
     * The store of one session, opening it lazily.
     *
     * @param sessionId session id
     * @return the open store
     */
    public TrajectoryStore storeOf(String sessionId) {
        return sink(sessionId).store();
    }

    /**
     * Whether the session already accumulated trajectory data.
     *
     * @param sessionId session id
     * @return true when the session store holds at least one record
     */
    public boolean hasData(String sessionId) {
        TrajectorySessionSink sink = sinks.get(sessionId);
        return sink != null && sink.hasData();
    }

    /**
     * Clear stored trajectory data of one session (session deleted).
     *
     * @param sessionId session id
     */
    public void clearSession(String sessionId) {
        TrajectorySessionSink sink = sinks.remove(sessionId);
        if (sink != null) {
            sink.stop();
            sink.store().clear();
            sink.store().close();
        }
    }

    @Override
    public void close() {
        for (TrajectorySessionSink sink : sinks.values()) {
            sink.stop();
            sink.store().close();
        }
        sinks.clear();
        traceSessions.clear();
        traceSubjects.clear();
    }

    private TrajectorySessionSink sink(String sessionId) {
        return sinks.computeIfAbsent(sessionId, id -> {
            TrajectoryStore store = TrajectoryStore.open(id, dbRoot);
            TrajectorySessionSink sink = new TrajectorySessionSink(id, store, settings,
                    commitListener);
            sink.start();
            return sink;
        });
    }

    private static String resolveSession(String sessionId, String subjectSessionId) {
        if (subjectSessionId != null && !subjectSessionId.isBlank()
                && !subjectSessionId.equals(sessionId)) {
            LOG.debug("Rejecting trajectory record of subject session {} (owner {})",
                    subjectSessionId, sessionId);
            return null;
        }
        return sessionId != null && !sessionId.isBlank() ? sessionId : null;
    }

    private static String normalizedSubject(String subjectId) {
        return subjectId == null || subjectId.isBlank()
                ? TrajectoryStore.SubjectIds.MAIN : subjectId;
    }
}
