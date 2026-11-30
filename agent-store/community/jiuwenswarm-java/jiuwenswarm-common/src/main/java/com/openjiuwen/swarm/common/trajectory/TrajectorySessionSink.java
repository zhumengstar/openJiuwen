/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.trajectory;

import com.openjiuwen.extensions.trajectory.OtlpSpanRecord;
import com.openjiuwen.extensions.trajectory.OtlpSpanSnapshotRecord;
import com.openjiuwen.extensions.trajectory.StreamFrameRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Writer pipeline of one session: a bounded queue drained by a dedicated
 * named thread, with latest-wins coalescing for running-span snapshots.
 *
 * <p>Mirrors the Python {@code TrajectoryRecordSink}: final records and
 * stream frames keep arrival order, snapshots collapse to the newest state
 * per {@code traceId:spanId}, and every committed batch fires the commit
 * listener used for {@code trace.updated} WS hints.</p>
 *
 * @since 0.2.5
 */
final class TrajectorySessionSink {

    private static final Logger LOG = LoggerFactory.getLogger(TrajectorySessionSink.class);

    private static final Object SNAPSHOT_MARKER = new Object();

    private final String sessionId;
    private final TrajectoryStore store;
    private final TrajectorySettings settings;
    private final Consumer<TrajectoryCommit> commitListener;
    private final LinkedBlockingQueue<Object> queue;
    private final Map<String, OtlpSpanSnapshotRecord> latestSnapshots = new ConcurrentHashMap<>();
    private final AtomicBoolean snapshotMarkerQueued = new AtomicBoolean(false);
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread writerThread;

    TrajectorySessionSink(String sessionId, TrajectoryStore store, TrajectorySettings settings,
                          Consumer<TrajectoryCommit> commitListener) {
        this.sessionId = sessionId;
        this.store = store;
        this.settings = settings;
        this.commitListener = commitListener;
        this.queue = new LinkedBlockingQueue<>(settings.queueSize());
    }

    /**
     * Start the writer thread.
     */
    void start() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        writerThread = new Thread(this::drainLoop, "trajectory-record-writer-" + sessionId);
        writerThread.setDaemon(true);
        writerThread.start();
    }

    /**
     * Stop the writer thread, draining the remaining queue entries.
     */
    void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        if (writerThread != null) {
            writerThread.interrupt();
            try {
                writerThread.join(5_000L);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                LOG.warn("Trajectory writer join interrupted for session {}", sessionId);
            }
        }
    }

    /**
     * The session store this sink writes to.
     *
     * @return the open store
     */
    TrajectoryStore store() {
        return store;
    }

    /**
     * Whether the session already accumulated trajectory data.
     *
     * @return true when the store holds at least one record
     */
    boolean hasData() {
        return store.hasData();
    }

    void enqueueFinal(OtlpSpanRecord record) {
        offer(record);
    }

    void enqueueSnapshot(OtlpSpanSnapshotRecord record) {
        latestSnapshots.put(record.recordId(), record);
        if (snapshotMarkerQueued.compareAndSet(false, true)) {
            offer(SNAPSHOT_MARKER);
        }
    }

    void enqueueFrame(StreamFrameRecord frame) {
        offer(frame);
    }

    private void offer(Object item) {
        if (!queue.offer(item)) {
            LOG.warn("Trajectory queue full for session {}; dropping one entry", sessionId);
        }
    }

    private void drainLoop() {
        while (running.get()) {
            try {
                Object head = queue.poll(settings.flushIntervalMs(),
                        java.util.concurrent.TimeUnit.MILLISECONDS);
                if (head == null) {
                    continue;
                }
                int processed = processBatch(head);
                if (processed >= settings.batchSize()) {
                    continue;
                }
                List<Object> rest = new java.util.ArrayList<>(queue.size());
                queue.drainTo(rest, settings.batchSize() - processed);
                for (Object item : rest) {
                    processOne(item);
                    processed++;
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            } catch (RuntimeException ex) {
                LOG.warn("Trajectory writer batch failed for session {}: {}",
                        sessionId, ex.getMessage());
            }
        }
        drainRemainingQuietly();
    }

    private int processBatch(Object head) {
        processOne(head);
        return 1;
    }

    private void processOne(Object item) {
        if (item == SNAPSHOT_MARKER) {
            snapshotMarkerQueued.set(false);
            flushSnapshots();
            return;
        }
        if (item instanceof OtlpSpanRecord finalRecord) {
            notifyCommit(store.upsertFinal(finalRecord));
            return;
        }
        if (item instanceof StreamFrameRecord frame) {
            notifyCommit(store.appendFrame(frame));
        }
    }

    private void flushSnapshots() {
        for (Map.Entry<String, OtlpSpanSnapshotRecord> entry : latestSnapshots.entrySet()) {
            if (latestSnapshots.remove(entry.getKey(), entry.getValue())) {
                notifyCommit(store.upsertSnapshot(entry.getValue()));
            }
        }
    }

    private void drainRemainingQuietly() {
        List<Object> remaining = new java.util.ArrayList<>(queue.size());
        queue.drainTo(remaining);
        for (Object item : remaining) {
            try {
                processOne(item);
            } catch (RuntimeException ex) {
                LOG.warn("Trajectory writer drain failed for session {}: {}",
                        sessionId, ex.getMessage());
            }
        }
        flushSnapshots();
    }

    private void notifyCommit(TrajectoryCommit commit) {
        if (commitListener != null) {
            try {
                commitListener.accept(commit);
            } catch (RuntimeException ex) {
                LOG.warn("Trajectory commit listener failed: {}", ex.getMessage());
            }
        }
    }
}
