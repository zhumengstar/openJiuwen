/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.guardrail;

/**
 * Where guardrail audit records finally land.
 *
 * <p>Called on the audit delivery thread with a record whose identity is already filled in. An
 * implementation only has to write; asynchrony, ordering and failure isolation are already done by
 * the dispatcher, so it must not start threads of its own or reach for thread-local context.</p>
 *
 * <p>The storage shape and how long records are kept are entirely this implementation's business.
 * Define a bean of this type to replace the default.</p>
 *
 * @since 0.1.1
 */
@FunctionalInterface
public interface GuardrailAuditSink {
    /**
     * Writes one record.
     *
     * @param record decision plus runtime identity
     * @since 0.1.1
     */
    void write(RuntimeGuardrailAuditRecord record);
}
