/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.governance;

import com.fasterxml.jackson.databind.node.NullNode;
import com.openjiuwen.gateway.governance.auth.AuthRule;
import com.openjiuwen.gateway.governance.auth.Principal;
import com.openjiuwen.gateway.governance.tenant.TenantResolver;
import com.openjiuwen.gateway.governance.validate.ParamValidator;
import com.openjiuwen.gateway.obs.GovernanceAuditor;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Shared ingress-governance orchestration G1→G3 (FEAT-011 L2 §4.2). Extracted
 * from the root-entry facade so the root and path entries run the identical
 * sequence and cannot drift: G1 authentication → G2 tenant resolution → G3
 * parameter validation (which also captures the JSON-RPC request id and binds
 * the agentId per entry). A rejection is audited at the failing step
 * (stage inferred from the stable code prefix) and rethrown.
 *
 * <p>The pipeline also owns the dual-error-face decoration (L2 §7.3, D3=c):
 * {@link #decorate} attaches the trace id to a governance error and — on the
 * path entry only — marks it for the standard JSON-RPC envelope face with the
 * captured request id. The root entry keeps the legacy flat face; the callback
 * entry keeps HTTP-status semantics (never a JSON-RPC face).
 *
 * <p>G4 (create idempotency) and the dispatch family stay in the facade
 * dispatcher: they need the replay value and the forwarding components, not
 * the governance sequence.
 *
 * @since 0.2.0
 */
@Component
public class GovernancePipeline {
    private final AuthRule authRule;
    private final TenantResolver tenantResolver;
    private final ParamValidator paramValidator;
    private final GovernanceAuditor auditor;

    /**
     * Construct.
     *
     * @param authRule        G1 authentication rule
     * @param tenantResolver  G2 tenant resolver
     * @param paramValidator  G3 parameter validator
     * @param auditor         G5 governance auditor
     */
    public GovernancePipeline(AuthRule authRule, TenantResolver tenantResolver,
            ParamValidator paramValidator, GovernanceAuditor auditor) {
        this.authRule = authRule;
        this.tenantResolver = tenantResolver;
        this.paramValidator = paramValidator;
        this.auditor = auditor;
    }

    /**
     * Create the per-request governance context before G1 runs: the raw body is
     * parked here and the entry kind decides the G3 agentId binding rule and the
     * error face. On the path entry the agentId is pre-injected from the path
     * segment (code-guaranteed addressing, L2 §3.8) before any governance step.
     *
     * @param rawBody     raw JSON-RPC body (parsed by G3)
     * @param entry       ingress entry kind (ROOT / PATH)
     * @param pathAgentId agentId from the path segment, or {@code null} on the root entry
     * @return the empty context to run the pipeline against
     */
    public GovernanceContext newContext(String rawBody, GovernanceContext.EntryKind entry, String pathAgentId) {
        GovernanceContext context = new GovernanceContext();
        context.setRawBody(rawBody);
        context.setEntry(entry);
        if (entry == GovernanceContext.EntryKind.PATH) {
            context.setAgentId(pathAgentId);
        }
        return context;
    }

    /**
     * Run G1→G3 in the frozen order (behavior-equivalent extraction of the
     * original inline sequence): G1 authenticates the credential, G2 resolves
     * the authoritative tenant (credential-bound; the self-reported header is
     * discarded), G3 validates the envelope and binds agentId/taskId/requestId.
     * A governance rejection is audited (G5) and rethrown — the caller renders
     * it via the advice after {@link #decorate}.
     *
     * @param context            context created by {@link #newContext}
     * @param authorization      raw {@code Authorization} header (may be absent)
     * @param selfReportedTenant raw {@code X-Tenant-Id} header (may be absent; discarded by G2)
     * @throws GovernanceException on any G1–G3 rejection (audited before rethrow)
     */
    public void run(GovernanceContext context, String authorization, String selfReportedTenant) {
        try {
            Principal principal = authRule.authenticate(authorization);
            String tenantId = tenantResolver.resolve(principal, selfReportedTenant);
            paramValidator.validate(context.rawBody(), context);
            context.setPrincipalId(principal.principalId());
            context.setTenantId(tenantId);
        } catch (GovernanceException ex) {
            auditor.auditRejected(context, ex);
            throw ex;
        }
    }

    /**
     * Decorate a governance error at the entry catch point (same position as
     * the legacy {@code setTraceId} calls): attach the request trace id, and on
     * the path entry mark the standard JSON-RPC face with the captured request
     * id (dual error face, L2 §7.3). Root and callback entries keep the legacy
     * face. The same exception is returned for {@code throw} chaining.
     *
     * @param context the request's governance context
     * @param ex      the governance error to decorate
     * @return the same exception, decorated
     */
    public GovernanceException decorate(GovernanceContext context, GovernanceException ex) {
        ex.setTraceId(context.traceId());
        if (context.entry() == GovernanceContext.EntryKind.PATH) {
            ex.markStandardFace();
            ex.setRpcId(context.requestId() != null ? context.requestId() : NullNode.getInstance());
        }
        return ex;
    }

    /**
     * Convert a non-{@link GovernanceException} failure into a decorated
     * governance error with a fixed message (used for the FEAT-048 handle /
     * tenant-scope projections on the path entry, where the §7.3 table maps
     * them to -32600). The caller supplies the same fixed message the global
     * handler uses — no sensitive detail is echoed.
     *
     * @param context the request's governance context
     * @param code    stable error code (ROUTE_HANDLE_INVALID / TENANT_SCOPE_VIOLATION)
     * @param message fixed, detail-free message
     * @return the decorated governance error to throw
     */
    public GovernanceException asGovernance(GovernanceContext context, String code, String message) {
        return decorate(context, new GovernanceException(HttpStatus.BAD_REQUEST, code, message));
    }
}
