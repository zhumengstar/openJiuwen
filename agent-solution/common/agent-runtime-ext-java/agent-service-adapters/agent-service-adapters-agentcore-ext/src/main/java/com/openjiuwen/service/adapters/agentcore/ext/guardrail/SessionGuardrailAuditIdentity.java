/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.guardrail;

import com.openjiuwen.core.session.SessionContextHolder;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.identity.TraceContextCarrier;

import java.util.Optional;

/**
 * Default identity resolver.
 *
 * <p>The conversation comes from the engine's session context, which agent-core sets on whichever
 * thread runs the tool call. Tenant and task travel on the request object and are found through
 * {@link GuardrailAuditScope} under that conversation, so they need nothing beyond the service
 * entry and are available in every deployment.</p>
 *
 * <p>The trace identifier is the exception. Nothing on the request carries it, so it comes from the
 * trajectory chain's carrier, which means <b>it is empty when the trajectory chain is switched
 * off</b>. That is a dependency on another feature's switch, not a property of the guardrail; the
 * other three fields deliberately do not share it.</p>
 *
 * @since 0.1.1
 */
public class SessionGuardrailAuditIdentity implements GuardrailAuditIdentity {
    private final TraceContextCarrier carrier;

    /**
     * Creates the resolver.
     *
     * @param carrier trace carrier; null when the trajectory chain is not active
     * @since 0.1.1
     */
    public SessionGuardrailAuditIdentity(final TraceContextCarrier carrier) {
        this.carrier = carrier;
    }

    @Override
    public final Fields resolve() {
        String conversationId = sessionConversationId();
        Optional<GuardrailAuditScope.Bound> bound = GuardrailAuditScope.find(conversationId);
        String tenantId = bound.map(GuardrailAuditScope.Bound::tenantId).orElse("");
        String taskId = bound.map(GuardrailAuditScope.Bound::taskId).orElse("");
        Optional<TraceContextCarrier.Entry> entry = conversationId.isEmpty() || carrier == null
                ? Optional.empty() : carrier.find(conversationId);
        String traceId = entry.map(found -> nullToEmpty(found.getTraceId())).orElse("");
        if (tenantId.isEmpty()) {
            tenantId = entry.map(found -> nullToEmpty(found.getTenantId())).orElse("");
        }
        // Runtime instance and client reference have no producer anywhere in the platform yet; the
        // record keeps their places so the gap stays visible instead of silently disappearing.
        return new Fields(tenantId, traceId, taskId, "", "", conversationId);
    }

    private static String sessionConversationId() {
        String sessionId = SessionContextHolder.resolveSessionId(SessionContextHolder.getCurrentSession());
        return nullToEmpty(sessionId);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
