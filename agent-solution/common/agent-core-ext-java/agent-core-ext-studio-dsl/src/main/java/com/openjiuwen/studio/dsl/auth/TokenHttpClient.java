/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.auth;

import java.util.Map;

/**
 * Minimal HTTP surface for token endpoints (injectable in tests).
 *
 * @since 0.1.1
 */
public interface TokenHttpClient {
    /**
     * HTTP exchange against a token endpoint.
     *
     * @param url request URL
     * @param method HTTP method
     * @param headers request headers
     * @param body request body (may be null)
     * @return response
     */
    TokenHttpResponse exchange(String url, String method, Map<String, String> headers, String body);

    /**
     * Creates a new TokenHttpResponse instance.
     *
     * @param status int value
     * @param headers {@code Map<String, String>} value
     * @param body String value
     */
    record TokenHttpResponse(int status, Map<String, String> headers, String body) {}
}
