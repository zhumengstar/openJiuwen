/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.api.v2;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Authentication port of the unified API (FEAT-048 L2 §3.4): the filter asks
 * one question — is this request authenticated? — and the adapter answers.
 * Production adapter is {@code static-token}; other adapters (mTLS, gateway
 * JWT) slot in behind this interface.
 *
 * @since 0.1.0 (2026)
 */
public interface RegistryAuthAdapter {
    /**
     * Evaluates the request credentials.
     *
     * @param request the inbound request
     * @return the verdict; {@code authenticated() == false} is answered 401
     */
    AuthResult authenticate(HttpServletRequest request);

    /**
     * Authentication verdict.
     *
     * @param authenticated whether the request carries valid credentials
     * @param message failure detail when rejected, null when accepted
     */
    record AuthResult(boolean authenticated, String message) {
    }
}
