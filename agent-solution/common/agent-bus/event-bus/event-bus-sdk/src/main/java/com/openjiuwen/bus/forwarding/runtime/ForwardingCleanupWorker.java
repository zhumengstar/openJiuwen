/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.runtime;

import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort.CleanupPolicy;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort.PurgeResult;
import com.openjiuwen.bus.forwarding.spi.ForwardingCleanupPort.PurgeResult.StopReason;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

/**
 * One synchronous cleanup tick: purge outbox terminal rows, then inbox terminal rows
 * (v830 terminal-row TTL cleanup).
 *
 * <p>Holds no thread, no scheduler, no transport — the {@code ForwardingDispatcherWorker}
 * style; production cadence comes from {@code ForwardingCleanupScheduler} (or any
 * driver a test chooses). The only dependencies are the cleanup port, the two
 * immutable policies (outbox / inbox carry independent retention horizons, so each
 * table gets its own {@link CleanupPolicy}), and the {@link EpochClock} used solely
 * for the run's cost log line.
 *
 * <p>Fault containment: {@link #runOnce} never throws. A purge that ends in
 * {@link StopReason#ERROR} is logged WARN with the cause (committed batches stand;
 * the remainder defers to the next tick), so a scheduler driving this worker on
 * {@code scheduleWithFixedDelay} never has its future cancelled by a cleanup
 * failure. Unexpected runtime exceptions are still possible from this method's own
 * code — the scheduler's tick wrapper is the second isolation layer.
 *
 * <p>Authority: {@code event-bus-DB-outbox-inbox-终态数据TTL清理-修改方案.md} (v2) §4.3/§7.
 *
 * @since 0.1.0
 */
public final class ForwardingCleanupWorker {
    private static final Logger log = LoggerFactory.getLogger(ForwardingCleanupWorker.class);

    private final ForwardingCleanupPort cleanupPort;
    private final CleanupPolicy outboxPolicy;
    private final CleanupPolicy inboxPolicy;
    private final EpochClock clock;

    /** Per-process instance id for the run log line (multi-instance attribution). */
    private final String instanceId;

    /**
     * Construct the cleanup worker.
     *
     * @param cleanupPort  the terminal-row TTL cleanup port (JDBC or in-memory double)
     * @param outboxPolicy the outbox retention horizons and batching budget
     * @param inboxPolicy  the inbox retention horizons and batching budget
     * @param clock        the epoch-millis source for the run's cost log line
     * @param instanceId   the per-process instance id stamped on the run log line
     */
    public ForwardingCleanupWorker(ForwardingCleanupPort cleanupPort, CleanupPolicy outboxPolicy,
                                   CleanupPolicy inboxPolicy, EpochClock clock, String instanceId) {
        this.cleanupPort = Objects.requireNonNull(cleanupPort, "cleanupPort is required");
        this.outboxPolicy = Objects.requireNonNull(outboxPolicy, "outboxPolicy is required");
        this.inboxPolicy = Objects.requireNonNull(inboxPolicy, "inboxPolicy is required");
        this.clock = Objects.requireNonNull(clock, "clock is required");
        this.instanceId = Objects.requireNonNull(instanceId, "instanceId is required");
    }

    /**
     * Run one cleanup tick: purge both tables' terminal rows past their retention
     * horizons and log the outcome. Never throws.
     */
    public void runOnce() {
        long start = clock.epochMillis();
        PurgeResult outbox = cleanupPort.purgeOutboxTerminal(outboxPolicy);
        PurgeResult inbox = cleanupPort.purgeInboxTerminal(inboxPolicy);
        log.info("bus cleanup[{}]: outbox deleted={} stop={} / inbox deleted={} stop={} / costMs={}",
                instanceId,
                outbox.deletedRows(), outbox.stoppedReason(),
                inbox.deletedRows(), inbox.stoppedReason(),
                clock.epochMillis() - start);
        if (outbox.stoppedReason() == StopReason.ERROR) {
            log.warn("bus cleanup outbox run aborted after {} deleted rows", outbox.deletedRows(),
                    outbox.error());
        }
        if (inbox.stoppedReason() == StopReason.ERROR) {
            log.warn("bus cleanup inbox run aborted after {} deleted rows", inbox.deletedRows(),
                    inbox.error());
        }
    }
}
