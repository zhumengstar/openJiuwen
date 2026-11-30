/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.extensions.agentos.auth;

/**
 * Issue short-lived SSH key pairs for TUI / launcher handoff.
 *
 * <p>Mirrors Python's {@code SshKeyIssuer} Protocol in
 * {@code extensions/agentos/auth/ssh_key_issuer.py}.
 *
 * @since 0.2.0
 */
public interface SshKeyIssuer {

    /**
     * Generate a key pair, register the public fingerprint, return private key (OpenSSH format).
     *
     * @param userId     business user identity
     * @param username   SSH username
     * @param sessionId  associated session id
     * @param ttlSec     time-to-live in seconds (0 = no expiry)
     * @return OpenSSH-format private key string
     */
    String issueEphemeralKey(String userId, String username, String sessionId, double ttlSec);
}
