/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.common.security;

/**
 * token 打码（逐字对齐 Python backend/app/api/admin_model.py 与 admin_mcp.py 的 _to_dict：
 * {@code ("*" * min(len(token), 8)) if token else ""}——token 永不明文回传前端）。
 *
 * @since 0.1.0
 */
public final class TokenMasker {
    private TokenMasker() {
    }

    /**
     * 非空 token → "*" × min(len, 8)；null / 空串 → ""（Python falsy 语义；
     * 全空白串在 Python 中为 truthy，照常打码，此处保持一致）。
     *
     * @param token token
     * @return result
     */
    public static String mask(String token) {
        if (token == null || token.isEmpty()) {
            return "";
        }
        return "*".repeat(Math.min(token.length(), 8));
    }
}
