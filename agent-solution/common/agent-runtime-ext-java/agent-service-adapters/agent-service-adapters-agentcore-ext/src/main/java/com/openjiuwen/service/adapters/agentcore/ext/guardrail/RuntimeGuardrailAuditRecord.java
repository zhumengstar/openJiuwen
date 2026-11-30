/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.guardrail;

import com.openjiuwen.agents.toolguardrail.audit.GuardrailDecisionRecord;

/**
 * One guardrail decision plus the runtime identity it happened under.
 *
 * <p>The guardrail's own summary carries no request identity: the trace five-tuple is produced by
 * the runtime, so the guardrail neither collects nor invents it. This type is where the two halves
 * meet, and it lives on the runtime side for the same reason — the guardrail should not have to
 * know what a tenant or a task is. It is also the join point for any future runtime-side producer
 * (confirmation lifecycle facts, say), which is why the decision summary is a field rather than
 * something flattened into this record.</p>
 *
 * <p>Any identity field may be empty: a missing identifier degrades the record, it does not
 * justify dropping it.</p>
 *
 * @param decision the guardrail's decision summary
 * @param tenantId tenant identifier, empty when unresolved
 * @param traceId trace identifier, empty when unresolved
 * @param taskId task identifier, empty when unresolved
 * @param runtimeId runtime instance identifier, empty when unresolved
 * @param clientRef client reference, empty when unresolved
 * @param conversationId conversation identifier, empty when unresolved
 * @since 0.1.1
 */
public record RuntimeGuardrailAuditRecord(GuardrailDecisionRecord decision, String tenantId, String traceId,
        String taskId, String runtimeId, String clientRef, String conversationId) {
}
