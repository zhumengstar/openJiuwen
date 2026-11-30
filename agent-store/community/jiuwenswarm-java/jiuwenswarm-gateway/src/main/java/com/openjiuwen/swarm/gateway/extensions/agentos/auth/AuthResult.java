/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.extensions.agentos.auth;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Authentication result (mirrors Python {@code AuthResult}).
 *
 * <p>Successful results carry {@code userId} and {@code extensions}; failed results
 * carry an {@code error} message.
 *
 * @since 0.2.0
 */
public class AuthResult {

    private final boolean success;
    private final String userId;
    private final String error;
    private final Map<String, Object> extensions;

    public AuthResult(boolean success, String userId, String error, Map<String, Object> extensions) {
        this.success = success;
        this.userId = userId != null ? userId : "";
        this.error = error != null ? error : "";
        this.extensions = extensions != null ? extensions : new LinkedHashMap<>();
    }

    public static AuthResult success(String userId, Map<String, Object> extensions) {
        return new AuthResult(true, userId, "", extensions);
    }

    public static AuthResult failure(String error, Map<String, Object> extensions) {
        return new AuthResult(false, "", error, extensions);
    }

    public boolean isSuccess() { return success; }
    public String getUserId() { return userId; }
    public String getError() { return error; }
    public Map<String, Object> getExtensions() { return extensions; }
}
