/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.guardrail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Default sink: writes the record to the runtime log channel.
 *
 * <p>It makes decisions visible wherever the runtime's logs go, which is what an agent that has not
 * thought about audit yet should get. Deployments with retention or query requirements define their
 * own sink bean; nothing else changes when they do.</p>
 *
 * @since 0.1.1
 */
public class LoggingGuardrailAuditSink implements GuardrailAuditSink {
    private static final Logger LOGGER = LoggerFactory.getLogger(LoggingGuardrailAuditSink.class);

    @Override
    public void write(RuntimeGuardrailAuditRecord record) {
        LOGGER.info("Guardrail decision={} tool={} toolCallId={} matchedRule={} tenantId={} traceId={} taskId={}"
                        + " runtimeId={} clientRef={} conversationId={}",
                record.decision().getDecision(), record.decision().getToolName(),
                record.decision().getToolCallId(), record.decision().getMatchedRule(), record.tenantId(),
                record.traceId(), record.taskId(), record.runtimeId(), record.clientRef(),
                record.conversationId());
    }
}
