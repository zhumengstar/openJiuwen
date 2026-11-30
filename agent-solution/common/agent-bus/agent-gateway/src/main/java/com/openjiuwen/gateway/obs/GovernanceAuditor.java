/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.obs;

import com.openjiuwen.gateway.governance.GovernanceContext;
import com.openjiuwen.gateway.governance.GovernanceException;

import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Optional;

/**
 * Builds {@link AuditEvent}s from the governance context and dispatches them to
 * the {@link AuditSink} (FEAT-011 L2 §3.7). Called by the facade: PASSED after
 * G1–G4 all pass, REJECTED at the failure point. The reject stage is inferred
 * from the stable error-code prefix (AUTH_*→G1, TENANT_*→G2, VALIDATION_*→G3,
 * IDEMPOTENCY_*→G4) so existing G throws need not carry a stage field.
 *
 * <p>Discovery and callback entries (L2 §2.9/§2.10, M3-5) audit through
 * {@link #auditDiscovery} / {@link #auditCallback}: the callback records the
 * lifecycle stage (RECEIVED / REJECTED / FORWARDED / FORWARD_FAILED) and the
 * notification id (header-first, body-extraction fallback — audit correlation
 * only, never the credential).
 *
 * @since 0.1.0
 */
@Component
public class GovernanceAuditor {
    private final AuditSink sink;

    /**
     * Construct.
     *
     * @param sink audit sink
     */
    public GovernanceAuditor(AuditSink sink) {
        this.sink = sink;
    }

    /**
     * Audit a governance pass (after G4).
     *
     * @param ctx governance context
     */
    public void auditPassed(GovernanceContext ctx) {
        sink.record(new AuditEvent(ctx.traceId(), ctx.principalId(), ctx.tenantId(), ctx.method(),
                AuditEvent.Outcome.PASSED, null, null, Instant.now(),
                null, pathAgentId(ctx).orElse(null), null));
    }

    /**
     * Audit a governance rejection (at the failing step).
     *
     * @param ctx governance context (may be partially populated)
     * @param ex  the failure carrying the stable code
     */
    public void auditRejected(GovernanceContext ctx, GovernanceException ex) {
        sink.record(new AuditEvent(ctx.traceId(), ctx.principalId(), ctx.tenantId(), ctx.method(),
                AuditEvent.Outcome.REJECTED, stageFromCode(ex.code()).orElse(null), ex.code(), Instant.now(),
                null, pathAgentId(ctx).orElse(null), null));
    }

    /**
     * Audit a discovery-endpoint pull (L2 §2.9: 拉卡行为入审计). PASSED with no
     * code after the rewritten card is served; REJECTED (stage DISCOVERY) with
     * the stable code on any failure.
     *
     * @param ctx  governance context (agentId = path agent, traceId set)
     * @param code stable error code, or {@code null} on success
     */
    public void auditDiscovery(GovernanceContext ctx, String code) {
        boolean rejected = code != null;
        sink.record(new AuditEvent(ctx.traceId(), ctx.principalId(), ctx.tenantId(), null,
                rejected ? AuditEvent.Outcome.REJECTED : AuditEvent.Outcome.PASSED,
                rejected ? "DISCOVERY" : null, code, Instant.now(),
                null, pathAgentId(ctx).orElse(null), null));
    }

    /**
     * Audit one callback-forwarding lifecycle stage (L2 §2.10 / §3.9):
     * RECEIVED → REJECTED (auth / tenant / size / routing refusal) or FORWARDED
     * (status passthrough) / FORWARD_FAILED (transport failure). The
     * notification id is audit-correlation only and the callback credential is
     * never recorded.
     *
     * @param ctx            governance context (agentId = path agent, traceId set)
     * @param notificationId notification id (header-first, body fallback); may be absent
     * @param stage          RECEIVED / REJECTED / FORWARDED / FORWARD_FAILED
     * @param code           stable error code, or {@code null} on success stages
     */
    public void auditCallback(GovernanceContext ctx, String notificationId, String stage, String code) {
        boolean failed = "REJECTED".equals(stage) || "FORWARD_FAILED".equals(stage);
        sink.record(new AuditEvent(ctx.traceId(), ctx.principalId(), ctx.tenantId(), null,
                failed ? AuditEvent.Outcome.REJECTED : AuditEvent.Outcome.PASSED,
                null, code, Instant.now(), notificationId, pathAgentId(ctx).orElse(null), stage));
    }

    /**
     * Path-derived agentId: recorded on the path / discovery / callback entries
     * (where the addressing is code-guaranteed), never on the root entry (where
     * {@code ctx.agentId()} is caller-declared target info, not a path agent).
     *
     * @param ctx governance context
     * @return the path agentId, or empty on the root entry / unset entry
     */
    private static Optional<String> pathAgentId(GovernanceContext ctx) {
        GovernanceContext.EntryKind entry = ctx.entry();
        if (entry != null && entry != GovernanceContext.EntryKind.ROOT) {
            return Optional.ofNullable(ctx.agentId());
        }
        return Optional.empty();
    }

    private static Optional<String> stageFromCode(String code) {
        if (code == null) {
            return Optional.empty();
        }
        if (code.startsWith("AUTH_")) {
            return Optional.of("G1");
        }
        if (code.startsWith("TENANT_")) {
            return Optional.of("G2");
        }
        if (code.startsWith("VALIDATION_")) {
            return Optional.of("G3");
        }
        if (code.startsWith("IDEMPOTENCY_")) {
            return Optional.of("G4");
        }
        return Optional.empty();
    }
}
