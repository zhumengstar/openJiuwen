/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.agentos.auth;

/** Issues a short-lived SSH private key and registers its public fingerprint. */
@FunctionalInterface
public interface SshKeyIssuer {
    String issueEphemeralKey(String userId, String username, String sessionId, double ttlSeconds);
}
