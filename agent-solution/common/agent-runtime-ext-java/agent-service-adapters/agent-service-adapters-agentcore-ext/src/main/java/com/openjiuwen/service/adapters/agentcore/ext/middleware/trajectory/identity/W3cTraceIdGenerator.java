/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.identity;

import java.security.SecureRandom;

/**
 * W3C 格式 trace_id 降级生成器（32 位小写 hex）。上游未传链路标识时按本格式生成
 * 并打 degraded 标记，保证下游消费方解析口径一致。
 *
 * @since 2026-08-28
 */
public final class W3cTraceIdGenerator {
    private static final SecureRandom RANDOM = new SecureRandom();

    private W3cTraceIdGenerator() {
    }

    /**
     * Generates a W3C-format trace id (32 lowercase hex chars).
     *
     * @return generated trace id
     */
    public static String generate() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
