/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.bus.forwarding.spi;

import java.util.Objects;

/**
 * Receiver-side dedup / idempotency / audit record for the C3 inbox substrate
 * (Stage 8 / 9).
 *
 * <p>Mirrors the inbox record schema of {@code ICD-Agent-Bus-Forwarding-Runtime}
 * field-for-field: the receiver writes a record on first arrival
 * ({@link ForwardingInboxPort#receive}) keyed by the dedup key
 * {@code (tenantId, messageId, consumerServiceId)}, and mutates it through the
 * inbox state machine. {@code idempotencyKey} is an audit-only envelope field
 * (MI8-004); the dedup key is the triple below, not {@code idempotencyKey}.
 *
 * <p>Stage 9 (MI9-003)固化 the runtime ICD condition-field rules in the compact
 * constructor: {@code CONSUMED} requires a positive {@code consumedAtMillisEpoch}
 * and no failure code; {@code DUPLICATE_SUPPRESSED} requires the
 * {@code DUPLICATE_SUPPRESSED} failure code; {@code REJECTED} requires a
 * non-null failure code; {@code RECEIVED} carries no failure code and
 * {@code consumedAtMillisEpoch == 0} (unset).
 *
 * <p>V5 (v830 terminal-row TTL cleanup) adds {@code updatedAtMillisEpoch}: the
 * last-mutation instant the JDBC adapter stamps on every write ({@code receive}
 * sets it to the arrival instant; {@code markConsumed} / {@code markRejected} /
 * {@code upsertRejected} stamp it on the terminal transition), mirroring the
 * outbox's {@code updated_at}. The cleanup worker's retention horizon is measured
 * from it, so a terminal row is kept for the full retention window after reaching
 * its terminal state. The V5 backfill maps existing CONSUMED rows to their
 * {@code consumedAtMillisEpoch} (equal on every write path), so the constructor
 * enforces {@code updatedAtMillisEpoch >= consumedAtMillisEpoch} for CONSUMED —
 * at-or-after rather than equality, staying robust to future paths that re-stamp
 * {@code updated_at} without touching {@code consumed_at}.
 *
 * <p>Forbidden-payload invariant (HD4): same as the outbox record — no payload
 * body, no token stream, no Task execution state, no physical endpoint.
 *
 * <p>Authority: {@code ICD-Agent-Bus-Forwarding-Runtime} (inbox record fields);
 * {@code architecture/L2-Low-Level-Design/agent-bus/forwarding-outbox-inbox.md §4.2};
 * {@code architecture/L2-Low-Level-Design/agent-bus/forwarding-persistence.md §3}.
 */
// scope: forwarding substrate — dedup / audit inbox record; never a payload body
public record ForwardingInboxRecord(
        String tenantId,
        ForwardingMessageId messageId,
        String consumerServiceId,
        ForwardingStatus.Inbox status,
        long receivedAtMillisEpoch,
        long consumedAtMillisEpoch,
        long updatedAtMillisEpoch,
        ForwardingFailureCode failureCode
) {
    public ForwardingInboxRecord {
        Objects.requireNonNull(tenantId, "tenantId is required");
        if (tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        Objects.requireNonNull(messageId, "messageId is required");
        Objects.requireNonNull(consumerServiceId, "consumerServiceId is required");
        if (consumerServiceId.isBlank()) {
            throw new IllegalArgumentException("consumerServiceId must not be blank");
        }
        Objects.requireNonNull(status, "status is required");
        requireCondition(updatedAtMillisEpoch > 0,
                "inbox record requires updatedAtMillisEpoch > 0 (V5: last-mutation instant)");
        validateStatusInvariants(status, consumedAtMillisEpoch, updatedAtMillisEpoch, failureCode);
    }

    /**
     * Per-status condition-field invariants (MI9-003). {@code consumedAtMillisEpoch == 0}
     * denotes "unset" (long primitive); only {@code CONSUMED} requires a positive value.
     * {@code updatedAtMillisEpoch} (V5) is the last-mutation instant the cleanup retention
     * is measured from — for CONSUMED it must be at-or-after the consume instant (equal on
     * every current write path and on the V5 backfill).
     *
     * @param status the inbox status to validate
     * @param consumedAtMillisEpoch the consumption instant (0 denotes unset)
     * @param updatedAtMillisEpoch the last-mutation instant (V5; always positive)
     * @param failureCode the failure code (may be null depending on status)
     */
    static void validateStatusInvariants(ForwardingStatus.Inbox status,
                                         long consumedAtMillisEpoch,
                                         long updatedAtMillisEpoch,
                                         ForwardingFailureCode failureCode) {
        switch (status) {
            case RECEIVED -> requireCondition(failureCode == null,
                    "RECEIVED inbox record must not carry a failureCode");
            case CONSUMED -> {
                requireCondition(failureCode == null,
                        "CONSUMED inbox record must not carry a failureCode");
                requireCondition(consumedAtMillisEpoch > 0,
                        "CONSUMED inbox record requires consumedAtMillisEpoch > 0");
                requireCondition(updatedAtMillisEpoch >= consumedAtMillisEpoch,
                        "CONSUMED inbox record requires updatedAtMillisEpoch >= consumedAtMillisEpoch");
            }
            case DUPLICATE_SUPPRESSED -> requireCondition(
                    failureCode == ForwardingFailureCode.DUPLICATE_SUPPRESSED,
                    "DUPLICATE_SUPPRESSED inbox record requires failureCode DUPLICATE_SUPPRESSED");
            case REJECTED -> requireCondition(failureCode != null,
                    "REJECTED inbox record requires a non-null failureCode");
        }
    }

    private static void requireCondition(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }

    /**
     * Whether this inbox record is in a terminal state.
     *
     * @return true if the status is DUPLICATE_SUPPRESSED, CONSUMED, or REJECTED
     */
    public boolean isTerminal() {
        return status == ForwardingStatus.Inbox.DUPLICATE_SUPPRESSED
                || status == ForwardingStatus.Inbox.CONSUMED
                || status == ForwardingStatus.Inbox.REJECTED;
    }
}
