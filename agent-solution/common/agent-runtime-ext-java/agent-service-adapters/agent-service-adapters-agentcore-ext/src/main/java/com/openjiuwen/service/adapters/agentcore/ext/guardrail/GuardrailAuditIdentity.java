/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.guardrail;

/**
 * Resolves the runtime identity of the call currently being judged.
 *
 * <p>Implementations are called on the thread running the tool call, never on the delivery thread:
 * the identity lives in thread-local context, so reading it anywhere else yields nothing.</p>
 *
 * @since 0.1.1
 */
@FunctionalInterface
public interface GuardrailAuditIdentity {
    /**
     * Reads the current identity.
     *
     * @return identity fields; any field may be empty when it cannot be resolved
     * @since 0.1.1
     */
    Fields resolve();

    /**
     * The five-tuple plus the conversation it belongs to.
     *
     * @param tenantId tenant identifier
     * @param traceId trace identifier
     * @param taskId task identifier
     * @param runtimeId runtime instance identifier
     * @param clientRef client reference
     * @param conversationId conversation identifier
     * @since 0.1.1
     */
    record Fields(String tenantId, String traceId, String taskId, String runtimeId, String clientRef,
            String conversationId) {
        /** Every field unresolved. */
        public static final Fields EMPTY = new Fields("", "", "", "", "", "");
    }
}
