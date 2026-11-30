/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.test;

import com.openjiuwen.bus.forwarding.runtime.ForwardingStateMachine;
import com.openjiuwen.bus.forwarding.spi.ClaimDueRequest;
import com.openjiuwen.bus.forwarding.spi.ForwardingEnvelope;
import com.openjiuwen.bus.forwarding.spi.ForwardingFailureCode;
import com.openjiuwen.bus.forwarding.spi.ForwardingLease;
import com.openjiuwen.bus.forwarding.spi.ForwardingLeaseException;
import com.openjiuwen.bus.forwarding.spi.ForwardingMessageId;
import com.openjiuwen.bus.forwarding.spi.ForwardingOutboxClaimPort;
import com.openjiuwen.bus.forwarding.spi.ForwardingOutboxPort;
import com.openjiuwen.bus.forwarding.spi.ForwardingOutboxRecord;
import com.openjiuwen.bus.forwarding.spi.ForwardingReceipt;
import com.openjiuwen.bus.forwarding.spi.ForwardingStatus;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * In-memory test double for {@link ForwardingOutboxPort} and
 * {@link ForwardingOutboxClaimPort} — NON-PRODUCTION.
 *
 * <p>Backed by a {@link LinkedHashMap} keyed by {@code (tenantId, messageId)}
 * (the outbox unique key). Stores the full {@link ForwardingOutboxRecord}
 * projection including source / target service ids and the claim {@link ForwardingLease}.
 * Validates every transition through {@link ForwardingStateMachine} before
 * mutating, mirroring the contract a real JDBC implementation must honour: the
 * claim / lease semantics (atomic due-selection, single-owner lease, expired-lease
 * reclaim, terminal-unclaimable) are exercised directly. Tenant-scoped: a key
 * miss for a cross-tenant lookup surfaces as "not found" (explicit failure),
 * never a cross-tenant read.
 *
 * <p>Authority: {@code architecture/L2-Low-Level-Design/agent-bus/forwarding-outbox-inbox.md §4.1};
 * {@code architecture/L2-Low-Level-Design/agent-bus/forwarding-persistence.md §4}.
 *
 * @since 0.1.0
 */
// non-production — test fixture only; real persistence is Stage 8
public final class InMemoryForwardingOutbox
        implements ForwardingOutboxPort, ForwardingOutboxClaimPort {
    private final Map<Key, Entry> store = new LinkedHashMap<>();
    private final ForwardingStateMachine stateMachine = new ForwardingStateMachine();

    private record Key(String tenantId, String messageId) {}

    /** Mutable in-memory row; the public surface exposes immutable {@link ForwardingOutboxRecord}s. */
    private static final class Entry {
        private final ForwardingEnvelope envelope;
        private final String sourceServiceId;
        private final String targetServiceId;
        private final long createdAt;
        private ForwardingStatus.Outbox status;
        private int attemptCount;
        private long nextAttemptAt;
        private long updatedAt;
        private ForwardingFailureCode lastFailureCode;
        private ForwardingLease lease;

        Entry(ForwardingEnvelope envelope, String sourceServiceId, String targetServiceId,
              ForwardingStatus.Outbox status, long createdAt) {
            this.envelope = envelope;
            this.sourceServiceId = sourceServiceId;
            this.targetServiceId = targetServiceId;
            this.status = status;
            this.createdAt = createdAt;
            this.updatedAt = createdAt;
        }
    }

    @Override
    public synchronized ForwardingReceipt enqueue(ForwardingEnvelope envelope,
                                                  String sourceServiceId, String targetServiceId,
                                                  long nowMillisEpoch) {
        Objects.requireNonNull(envelope, "envelope is required");
        requireNonBlank(sourceServiceId, "sourceServiceId");
        requireNonBlank(targetServiceId, "targetServiceId");
        Key key = new Key(envelope.tenantId(), envelope.messageId().value());
        if (store.containsKey(key)) {
            // idempotent re-enqueue: return already-accepted, do not mutate
            return ForwardingReceipt.accepted(envelope.messageId(), envelope.tenantId(), nowMillisEpoch);
        }
        ForwardingStatus.Outbox status =
                stateMachine.transitOutbox(null, ForwardingStateMachine.OutboxEvent.ENQUEUE);
        Entry entry = new Entry(envelope, sourceServiceId, targetServiceId, status, nowMillisEpoch);
        store.put(key, entry);
        return ForwardingReceipt.accepted(envelope.messageId(), envelope.tenantId(), nowMillisEpoch);
    }

    @Override
    public synchronized ForwardingStatus.Outbox markAcked(ForwardingMessageId id, String tenantId,
                                                           String leaseOwner) {
        return leaseGuardedMutate(id, tenantId, leaseOwner,
                new OutboxMutation(ForwardingStateMachine.OutboxEvent.ACK, null, 0L));
    }

    @Override
    public synchronized ForwardingStatus.Outbox scheduleRetry(ForwardingMessageId id, String tenantId,
                                                              String leaseOwner, ForwardingFailureCode code,
                                                              long nextAttemptAtMillisEpoch) {
        Objects.requireNonNull(code, "code is required for scheduleRetry");
        if (!code.retryable()) {
            throw new IllegalArgumentException(
                    "scheduleRetry requires a retryable failureCode; " + code + " is not retryable (MI9-004)");
        }
        return leaseGuardedMutate(id, tenantId, leaseOwner,
                new OutboxMutation(ForwardingStateMachine.OutboxEvent.RETRY, code, nextAttemptAtMillisEpoch));
    }

    @Override
    public synchronized ForwardingStatus.Outbox moveToDlq(ForwardingMessageId id, String tenantId,
                                                           String leaseOwner, ForwardingFailureCode code) {
        Objects.requireNonNull(code, "code is required for moveToDlq");
        if (code.dedup()) {
            throw new IllegalArgumentException(
                    "moveToDlq must not carry a dedup failureCode (MI9-004)");
        }
        return leaseGuardedMutate(id, tenantId, leaseOwner,
                new OutboxMutation(ForwardingStateMachine.OutboxEvent.EXHAUST_RETRIES, code, 0L));
    }

    @Override
    public synchronized ForwardingStatus.Outbox markExpired(ForwardingMessageId id, String tenantId,
                                                            String leaseOwner) {
        return leaseGuardedMutate(id, tenantId, leaseOwner,
                new OutboxMutation(ForwardingStateMachine.OutboxEvent.EXPIRE,
                        ForwardingFailureCode.DELIVERY_TIMEOUT, 0L));
    }

    @Override
    public synchronized ForwardingStatus.Outbox statusOf(ForwardingMessageId id, String tenantId) {
        return requireEntry(id, tenantId).status;
    }

    @Override
    public synchronized List<ForwardingOutboxRecord> claimDue(String tenantId, long nowMillisEpoch,
                                                              int limit, String leaseOwner,
                                                              long leaseUntilMillisEpoch) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(leaseOwner, "leaseOwner");
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be > 0");
        }
        if (leaseUntilMillisEpoch <= nowMillisEpoch) {
            throw new IllegalArgumentException("leaseUntilMillisEpoch must be > nowMillisEpoch");
        }
        List<ForwardingOutboxRecord> claimed = new ArrayList<>();
        for (Map.Entry<Key, Entry> e : store.entrySet()) {
            Entry row = e.getValue();
            if (!e.getKey().tenantId.equals(tenantId)) {
                continue; // tenant scope (Rule R-C.c)
            }
            if (claimKindOf(row, nowMillisEpoch) == ClaimKind.NONE) {
                continue; // terminal, not-yet-due, or mid-dispatch under a live lease
            }
            claimed.add(doClaim(row, nowMillisEpoch, leaseOwner, leaseUntilMillisEpoch));
            if (claimed.size() >= limit) {
                break;
            }
        }
        return claimed;
    }

    @Override
    public synchronized Optional<ForwardingOutboxRecord> claim(ForwardingMessageId id, String tenantId,
                                                               long nowMillisEpoch, String leaseOwner,
                                                               long leaseUntilMillisEpoch) {
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(leaseOwner, "leaseOwner");
        Objects.requireNonNull(id, "id is required");
        if (leaseUntilMillisEpoch <= nowMillisEpoch) {
            throw new IllegalArgumentException("leaseUntilMillisEpoch must be > nowMillisEpoch");
        }
        Entry row = findEntryOrNull(id, tenantId);
        if (row == null || claimKindOf(row, nowMillisEpoch) == ClaimKind.NONE) {
            // unknown, terminal, not-yet-due, or mid-dispatch under another owner's live lease
            return Optional.empty();
        }
        // claim exactly the named row (targeted): defect A — the enqueue-then-produce path never
        // touches another role's naked record. Reclaim of an expired DISPATCHING lease (stuck holder)
        // re-drives a prior crashed attempt — HA: any instance may reclaim an expired lease.
        return Optional.of(doClaim(row, nowMillisEpoch, leaseOwner, leaseUntilMillisEpoch));
    }

    @Override
    public synchronized List<ForwardingOutboxRecord> claimDue(ClaimDueRequest request) {
        String tenantId = request.tenantId();
        long nowMillisEpoch = request.nowMillisEpoch();
        int limit = request.limit();
        String leaseOwner = request.leaseOwner();
        long leaseUntilMillisEpoch = request.leaseUntilMillisEpoch();
        String sourceServiceId = request.sourceServiceId();
        requireNonBlank(tenantId, "tenantId");
        requireNonBlank(leaseOwner, "leaseOwner");
        requireNonBlank(sourceServiceId, "sourceServiceId");
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be > 0");
        }
        if (leaseUntilMillisEpoch <= nowMillisEpoch) {
            throw new IllegalArgumentException("leaseUntilMillisEpoch must be > nowMillisEpoch");
        }
        List<ForwardingOutboxRecord> claimed = new ArrayList<>();
        for (Map.Entry<Key, Entry> e : store.entrySet()) {
            Entry row = e.getValue();
            if (!e.getKey().tenantId.equals(tenantId)) {
                continue; // tenant scope (Rule R-C.c)
            }
            if (!sourceServiceId.equals(row.sourceServiceId)) {
                continue; // source-scoped (defect A): only the caller's own records are claimable
            }
            if (claimKindOf(row, nowMillisEpoch) == ClaimKind.NONE) {
                continue; // terminal, not-yet-due, or mid-dispatch under a live lease
            }
            claimed.add(doClaim(row, nowMillisEpoch, leaseOwner, leaseUntilMillisEpoch));
            if (claimed.size() >= limit) {
                break;
            }
        }
        return claimed;
    }

    /**
     * Shared claim body: transition fresh / retry → DISPATCHING (reclaim stays DISPATCHING),
     * stamp the exclusive lease, update updatedAt, and return the immutable snapshot.
     * Used by both {@code claimDue} variants and the targeted {@code claim(id)}.
     *
     * @param row                  the in-memory row to claim (already confirmed due)
     * @param nowMillisEpoch       the claim instant
     * @param leaseOwner           identity of the claiming dispatcher instance
     * @param leaseUntilMillisEpoch instant until which the claim is exclusive
     * @return the claimed record snapshot (already DISPATCHING, leased to the caller)
     */
    private ForwardingOutboxRecord doClaim(Entry row, long nowMillisEpoch, String leaseOwner,
                                          long leaseUntilMillisEpoch) {
        ForwardingStatus.Outbox next = (row.status == ForwardingStatus.Outbox.DISPATCHING)
                ? ForwardingStatus.Outbox.DISPATCHING
                : stateMachine.transitOutbox(row.status, ForwardingStateMachine.OutboxEvent.BEGIN_DISPATCH);
        row.status = next;
        row.lease = new ForwardingLease(leaseOwner, leaseUntilMillisEpoch);
        row.updatedAt = nowMillisEpoch;
        return snapshot(row);
    }

    /** Why (or why not) a row is claimable at the given instant. */
    private enum ClaimKind {NONE, FRESH, RETRY, RECLAIM}

    private ClaimKind claimKindOf(Entry row, long nowMillisEpoch) {
        ForwardingLease existing = row.lease;
        if (existing != null && !existing.isExpiredAt(nowMillisEpoch)) {
            return ClaimKind.NONE; // held by an owner; not reclaimable yet
        }
        if (row.status == ForwardingStatus.Outbox.PENDING) {
            return ClaimKind.FRESH;
        }
        if (row.status == ForwardingStatus.Outbox.RETRY_SCHEDULED && row.nextAttemptAt <= nowMillisEpoch) {
            return ClaimKind.RETRY;
        }
        if (row.status == ForwardingStatus.Outbox.DISPATCHING
                && existing != null && existing.isExpiredAt(nowMillisEpoch)) {
            return ClaimKind.RECLAIM; // stuck holder reclaim
        }
        return ClaimKind.NONE;
    }

    @Override
    public synchronized boolean renewLease(ForwardingMessageId id, String tenantId, String leaseOwner,
                                           long leaseUntilMillisEpoch) {
        requireNonBlank(leaseOwner, "leaseOwner");
        Entry row = findEntryOrNull(id, tenantId);
        if (row == null || row.status != ForwardingStatus.Outbox.DISPATCHING
                || row.lease == null || !row.lease.isHeldBy(leaseOwner)) {
            return false;
        }
        row.lease = new ForwardingLease(leaseOwner, leaseUntilMillisEpoch);
        return true;
    }

    @Override
    public synchronized boolean releaseLease(ForwardingMessageId id, String tenantId, String leaseOwner) {
        requireNonBlank(leaseOwner, "leaseOwner");
        Entry row = findEntryOrNull(id, tenantId);
        if (row == null || row.lease == null || !row.lease.isHeldBy(leaseOwner)) {
            return false;
        }
        row.lease = null;
        return true;
    }

    /**
     * Test-only introspection: current attempt count.
     *
     * @param id the message id of the outbox entry
     * @param tenantId the tenant identity scoping the outbox entry
     * @return the current attempt count for the entry
     */
    public synchronized int attemptCountOf(ForwardingMessageId id, String tenantId) {
        return requireEntry(id, tenantId).attemptCount;
    }

    /**
     * Test-only introspection: the full record projection (tenant-scoped).
     *
     * @param id the message id of the outbox entry
     * @param tenantId the tenant identity scoping the outbox entry
     * @return the immutable {@link ForwardingOutboxRecord} projection
     */
    public synchronized ForwardingOutboxRecord recordOf(ForwardingMessageId id, String tenantId) {
        return snapshot(requireEntry(id, tenantId));
    }

    /**
     * Test-only introspection: number of distinct outbox records.
     *
     * @return the number of distinct outbox records in the store
     */
    public synchronized int entryCount() {
        return store.size();
    }

    /**
     * Package-private hook for {@link InMemoryForwardingCleanup} (v830 terminal-row TTL
     * cleanup): remove up to {@code limit} entries whose status is one of
     * {@code statuses} and whose {@code updatedAt} precedes {@code threshold},
     * oldest first — the in-memory mirror of the JDBC adapter's batched
     * {@code DELETE ... WHERE status IN (...) AND updated_at < threshold
     * ORDER BY updated_at LIMIT n}. Callers pass terminal statuses only, so in-flight
     * rows never match. Test fixture only; not part of the public double's contract.
     *
     * @param statuses the terminal statuses eligible for removal
     * @param threshold the exclusive updatedAt horizon (epoch millis)
     * @param limit the maximum number of entries to remove
     * @return the number of entries removed
     */
    synchronized int removeTerminalOlderThan(Collection<ForwardingStatus.Outbox> statuses,
                                             long threshold, int limit) {
        List<Key> victims = store.entrySet().stream()
                .filter(e -> statuses.contains(e.getValue().status)
                        && e.getValue().updatedAt < threshold)
                .sorted(Comparator.comparingLong(e -> e.getValue().updatedAt))
                .limit(limit)
                .map(Map.Entry::getKey)
                .toList();
        victims.forEach(store::remove);
        return victims.size();
    }

    /** Carries the outbox mutation intent: the state-machine event, the failure code, and the next-attempt instant. */
    private record OutboxMutation(ForwardingStateMachine.OutboxEvent event,
            ForwardingFailureCode failureCode, long nextAttemptAt) {}

    /**
     * Lease-owner guarded mutation (Stage 9, MI9-001). A record reaches
     * DISPATCHING only via {@code claimDue}; every outbound transition is
     * rejected unless the caller is the current lease holder of a DISPATCHING
     * record. The lease is cleared on terminal + retry (MI9-002).
     *
     * @param id the message id of the outbox entry
     * @param tenantId the tenant identity scoping the outbox entry
     * @param leaseOwner the lease owner claiming the record
     * @param mutation the mutation intent (event, failure code, next-attempt instant)
     * @return the resulting outbox status after the transition
     */
    private ForwardingStatus.Outbox leaseGuardedMutate(ForwardingMessageId id, String tenantId,
                                                       String leaseOwner, OutboxMutation mutation) {
        requireNonBlank(leaseOwner, "leaseOwner");
        Entry entry = store.get(new Key(tenantId, id.value()));
        if (entry == null) {
            throw new ForwardingLeaseException(ForwardingLeaseException.Reason.RECORD_NOT_FOUND,
                    "no outbox entry for tenantId=" + tenantId + " messageId=" + id.value());
        }
        if (entry.lease == null) {
            throw new ForwardingLeaseException(ForwardingLeaseException.Reason.NO_LEASE,
                    "no active lease on tenantId=" + tenantId + " messageId=" + id.value());
        }
        if (!entry.lease.isHeldBy(leaseOwner)) {
            throw new ForwardingLeaseException(ForwardingLeaseException.Reason.OWNER_MISMATCH,
                    "lease owner mismatch on tenantId=" + tenantId + " messageId=" + id.value()
                    + ": held by " + entry.lease.leaseOwner() + ", caller " + leaseOwner);
        }
        if (entry.status != ForwardingStatus.Outbox.DISPATCHING) {
            throw new ForwardingLeaseException(ForwardingLeaseException.Reason.NOT_DISPATCHING,
                    "record not DISPATCHING (status=" + entry.status + ") for tenantId=" + tenantId
                    + " messageId=" + id.value());
        }
        ForwardingStatus.Outbox next = stateMachine.transitOutbox(entry.status, mutation.event());
        entry.status = next;
        if (mutation.event() == ForwardingStateMachine.OutboxEvent.RETRY) {
            entry.attemptCount = entry.attemptCount + 1;
            entry.nextAttemptAt = mutation.nextAttemptAt();
        }
        entry.lastFailureCode = (next == ForwardingStatus.Outbox.ACKED)
                ? null
                : (mutation.failureCode() != null ? mutation.failureCode() : entry.lastFailureCode);
        entry.lease = null; // MI9-002: clear lease on terminal + retry
        entry.updatedAt = System.currentTimeMillis();
        return next;
    }

    private ForwardingOutboxRecord snapshot(Entry e) {
        String payloadRef = e.envelope.carriesPayloadRef() ? e.envelope.payloadRef() : null;
        return new ForwardingOutboxRecord(
                e.envelope.tenantId(),
                e.envelope.messageId(),
                e.sourceServiceId,
                e.targetServiceId,
                e.envelope.routeHandle(),
                payloadRef,
                e.status,
                e.attemptCount,
                e.nextAttemptAt,
                e.createdAt,
                e.updatedAt,
                e.lastFailureCode,
                e.lease,
                e.envelope.correlationId(),     // FEAT-013 cross-hop correlation (mirrored from envelope, §2.3.1)
                e.envelope.eventType(),         // FEAT-013/014 event-type (mirrored from envelope)
                e.envelope.traceId(),          // P-06: control plane mirrored envelope→record (first-class)
                e.envelope.idempotencyKey(),
                e.envelope.capability(),
                e.envelope.deadlineMillisEpoch(),
                e.envelope.inlinePayload(),   // P-06 (2b): bounded small body mirrored (first-class data)
                e.envelope.originalCaller()); // P-06: original caller serviceId mirrored (response routing)
    }

    private Entry requireEntry(ForwardingMessageId id, String tenantId) {
        Objects.requireNonNull(id, "id is required");
        Objects.requireNonNull(tenantId, "tenantId is required");
        Entry entry = findEntryOrNull(id, tenantId);
        if (entry == null) {
            throw new IllegalStateException(
                    "no outbox entry for tenantId=" + tenantId + " messageId=" + id.value());
        }
        return entry;
    }

    private Entry findEntryOrNull(ForwardingMessageId id, String tenantId) {
        return store.get(new Key(tenantId, id.value()));
    }

    private static void requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name + " is required");
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}
