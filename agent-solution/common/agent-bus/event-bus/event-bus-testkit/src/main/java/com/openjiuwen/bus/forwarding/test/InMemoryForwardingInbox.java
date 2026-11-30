/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.test;

import com.openjiuwen.bus.forwarding.runtime.ForwardingStateMachine;
import com.openjiuwen.bus.forwarding.spi.ForwardingEnvelope;
import com.openjiuwen.bus.forwarding.spi.ForwardingFailureCode;
import com.openjiuwen.bus.forwarding.spi.ForwardingInboxPort;
import com.openjiuwen.bus.forwarding.spi.ForwardingMessageId;
import com.openjiuwen.bus.forwarding.spi.ForwardingStatus;

import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * In-memory test double for {@link ForwardingInboxPort} — NON-PRODUCTION.
 *
 * <p>Backed by a {@link HashMap} keyed by {@code (tenantId, messageId,
 * consumerServiceId)} (the inbox dedup key). Validates every transition through
 * {@link ForwardingStateMachine}. Distinct consumers dedup independently. A re-arrival
 * of an in-flight {@code RECEIVED} row returns {@code RECEIVED} (legal
 * {@code ARRIVE_REDELIVER} self-loop, row untouched — re-process, at-least-once); a
 * re-arrival of a terminal row returns {@code DUPLICATE_SUPPRESSED} (suppress, no
 * re-execution, row untouched). Every write also stamps the row's {@code updatedAt}
 * (V5 parity with the JDBC adapter) — the horizon {@link InMemoryForwardingCleanup}
 * measures its retention from.
 *
 * <p>Authority: {@code architecture/L2-Low-Level-Design/agent-bus/forwarding-outbox-inbox.md §4.2}.
 *
 * @since 0.1.0
 */
// non-production — test fixture only; real persistence is Stage 8
public final class InMemoryForwardingInbox implements ForwardingInboxPort {
    private final Map<Key, Entry> store = new HashMap<>();
    private final ForwardingStateMachine stateMachine = new ForwardingStateMachine();

    private record Key(String tenantId, String messageId, String consumerServiceId) {}

    private record Entry(ForwardingStatus.Inbox status, long receivedAt,
            long consumedAt, long updatedAt, ForwardingFailureCode failureCode) {}

    @Override
    public ForwardingStatus.Inbox receive(ForwardingEnvelope envelope,
                                          String consumerServiceId, long nowMillisEpoch) {
        Objects.requireNonNull(envelope, "envelope is required");
        Objects.requireNonNull(consumerServiceId, "consumerServiceId is required");
        if (consumerServiceId.isBlank()) {
            throw new IllegalArgumentException("consumerServiceId must not be blank");
        }
        Key key = new Key(envelope.tenantId(), envelope.messageId().value(), consumerServiceId);
        Entry existing = store.get(key);
        if (existing == null) {
            ForwardingStatus.Inbox status =
                    stateMachine.transitInbox(null, ForwardingStateMachine.InboxEvent.ARRIVE_NEW);
            // V5: updated_at mirrors the JDBC adapter — stamped at receive, re-stamped on every
            // mutation; the in-memory cleanup double's retention horizon is measured from it.
            store.put(key, new Entry(status, nowMillisEpoch, 0L, nowMillisEpoch, null));
            return status;
        }
        // Re-arrival: an in-flight RECEIVED row (crash between receive and markConsumed) is
        // re-processed (legal ARRIVE_REDELIVER self-loop, row untouched, at-least-once); a
        // terminal row is suppressed (DUPLICATE_SUPPRESSED, no re-execution, row untouched).
        if (existing.status() == ForwardingStatus.Inbox.RECEIVED) {
            stateMachine.transitInbox(ForwardingStatus.Inbox.RECEIVED,
                    ForwardingStateMachine.InboxEvent.ARRIVE_REDELIVER);
            return ForwardingStatus.Inbox.RECEIVED;
        }
        return stateMachine.transitInbox(null, ForwardingStateMachine.InboxEvent.ARRIVE_DUPLICATE);
    }

    @Override
    public ForwardingStatus.Inbox markConsumed(ForwardingMessageId id, String tenantId,
                                               String consumerServiceId) {
        return mutate(id, tenantId, consumerServiceId,
                ForwardingStateMachine.InboxEvent.CONSUME, null);
    }

    @Override
    public ForwardingStatus.Inbox markRejected(ForwardingMessageId id, String tenantId,
                                               String consumerServiceId, ForwardingFailureCode code) {
        Objects.requireNonNull(id, "id is required");
        Objects.requireNonNull(tenantId, "tenantId is required");
        Objects.requireNonNull(consumerServiceId, "consumerServiceId is required");
        Objects.requireNonNull(code, "code is required for markRejected");
        // Mirrors JdbcForwardingInbox's upsert: a poison rejected BEFORE inbox.receive
        // (EventBusRelayWorker.rejectPoison, governance decode/correlation failure) has no
        // prior RECEIVED row, so markRejected INSERTs a REJECTED audit row directly; a prior
        // RECEIVED row is UPDATEd to REJECTED; an already-terminal row is left untouched
        // (idempotent). The next status is computed from RECEIVED + REJECT (always REJECTED).
        ForwardingStatus.Inbox next = stateMachine.transitInbox(
                ForwardingStatus.Inbox.RECEIVED, ForwardingStateMachine.InboxEvent.REJECT);
        Key key = new Key(tenantId, id.value(), consumerServiceId);
        Entry existing = store.get(key);
        long now = System.currentTimeMillis();
        if (existing == null) {
            store.put(key, new Entry(next, now, 0L, now, code));
        } else {
            if (existing.status() == ForwardingStatus.Inbox.RECEIVED) {
                store.put(key, new Entry(next, existing.receivedAt(), existing.consumedAt(), now, code));
            }
            // else: fall-through — already-terminal row left untouched (idempotent).
        }
        return next;
    }

    @Override
    public ForwardingStatus.Inbox statusOf(ForwardingMessageId id, String tenantId,
                                           String consumerServiceId) {
        Entry entry = requireEntry(id, tenantId, consumerServiceId);
        return entry.status();
    }

    private ForwardingStatus.Inbox mutate(ForwardingMessageId id, String tenantId,
                                          String consumerServiceId,
                                          ForwardingStateMachine.InboxEvent event,
                                          ForwardingFailureCode code) {
        Entry entry = requireEntry(id, tenantId, consumerServiceId);
        ForwardingStatus.Inbox next = stateMachine.transitInbox(entry.status(), event);
        long now = System.currentTimeMillis();
        long consumedAt = (next == ForwardingStatus.Inbox.CONSUMED)
                ? now : entry.consumedAt();
        store.put(new Key(tenantId, id.value(), consumerServiceId),
                new Entry(next, entry.receivedAt(), consumedAt, now, code));
        return next;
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
    synchronized int removeTerminalOlderThan(Collection<ForwardingStatus.Inbox> statuses,
                                             long threshold, int limit) {
        List<Key> victims = store.entrySet().stream()
                .filter(e -> statuses.contains(e.getValue().status())
                        && e.getValue().updatedAt() < threshold)
                .sorted(Comparator.comparingLong(e -> e.getValue().updatedAt()))
                .limit(limit)
                .map(Map.Entry::getKey)
                .toList();
        victims.forEach(store::remove);
        return victims.size();
    }

    private Entry requireEntry(ForwardingMessageId id, String tenantId, String consumerServiceId) {
        Objects.requireNonNull(id, "id is required");
        Objects.requireNonNull(tenantId, "tenantId is required");
        Objects.requireNonNull(consumerServiceId, "consumerServiceId is required");
        Entry entry = store.get(new Key(tenantId, id.value(), consumerServiceId));
        if (entry == null) {
            throw new IllegalStateException(
                    "no inbox entry for tenantId=" + tenantId
                    + " messageId=" + id.value() + " consumerServiceId=" + consumerServiceId);
        }
        return entry;
    }
}
