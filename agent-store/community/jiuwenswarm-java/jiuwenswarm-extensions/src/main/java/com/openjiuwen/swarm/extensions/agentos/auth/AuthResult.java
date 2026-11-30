/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.agentos.auth;

import java.util.Map;
import java.util.Collections;
import java.util.LinkedHashMap;

/** Authentication decision and authoritative identity. */
public record AuthResult(boolean success, String userId, String error, Map<String, Object> extensions) {
    public AuthResult {
        userId = userId == null ? "" : userId;
        error = error == null ? "" : error;
        extensions = Collections.unmodifiableMap(new LinkedHashMap<>(extensions == null ? Map.of() : extensions));
    }

    public static AuthResult success(String userId, Map<String, Object> extensions) {
        return new AuthResult(true, userId, "", extensions);
    }

    public static AuthResult failure(String error, String code) {
        return new AuthResult(false, "", error, code == null ? Map.of() : Map.of("error_code", code));
    }
}
