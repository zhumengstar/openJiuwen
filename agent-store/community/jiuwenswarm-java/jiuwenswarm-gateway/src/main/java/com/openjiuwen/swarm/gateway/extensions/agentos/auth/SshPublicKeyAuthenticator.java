/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.extensions.agentos.auth;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Verify SSH public-key fingerprints via {@link KeyRegistry}.
 *
 * <p>Mirrors Python's {@code SshPublicKeyAuthenticator} in
 * {@code extensions/agentos/auth/ssh_authenticator.py}.
 *
 * @since 0.2.0
 */
public class SshPublicKeyAuthenticator {

    private final KeyRegistry registry;

    public SshPublicKeyAuthenticator(KeyRegistry registry) {
        this.registry = registry;
    }

    public KeyRegistry getRegistry() {
        return registry;
    }

    /**
     * Look up a registered entry by fingerprint.
     */
    public KeyRegistryEntry lookupEntry(String fingerprint) {
        return registry.lookup(fingerprint);
    }

    /**
     * Sync verify for SSHServer callbacks that cannot await.
     *
     * @param fingerprint SSH public-key fingerprint
     * @param username   claimed username (may be empty)
     * @return auth result
     */
    public AuthResult verify(String fingerprint, String username) {
        fingerprint = fingerprint == null ? "" : fingerprint.strip();
        username = username == null ? "" : username.strip();
        if (fingerprint.isEmpty()) {
            Map<String, Object> ext = new LinkedHashMap<>();
            ext.put("error_code", "MISSING_FINGERPRINT");
            return AuthResult.failure("缺少 SSH fingerprint", ext);
        }
        KeyRegistryEntry entry = registry.lookup(fingerprint);
        if (entry == null) {
            Map<String, Object> ext = new LinkedHashMap<>();
            ext.put("error_code", "UNKNOWN_FINGERPRINT");
            return AuthResult.failure("未登记的 SSH 公钥", ext);
        }
        if (!username.isEmpty() && !username.equals(entry.getUsername())) {
            Map<String, Object> ext = new LinkedHashMap<>();
            ext.put("error_code", "USERNAME_MISMATCH");
            ext.put("expected_username", entry.getUsername());
            return AuthResult.failure("SSH username 与登记身份不一致", ext);
        }
        Map<String, Object> ext = new LinkedHashMap<>();
        ext.put("username", entry.getUsername());
        ext.put("auth_method", "ssh_public_key");
        ext.put("source", entry.getSource());
        ext.put("session_id", entry.getSessionId());
        ext.put("fingerprint", entry.getFingerprint());
        return AuthResult.success(entry.getUserId(), ext);
    }

    /**
     * Async authenticate (mirrors Python {@code authenticate}).
     */
    public CompletableFuture<AuthResult> authenticate(AuthContext context) {
        Map<String, Object> credentials = context.getCredentials();
        String fingerprint = "";
        String username = "";
        if (credentials != null) {
            fingerprint = strOr(credentials.get("fingerprint"));
            username = strOr(credentials.get("username"));
        }
        return CompletableFuture.completedFuture(verify(fingerprint, username));
    }

    private static String strOr(Object v) {
        return v == null ? "" : String.valueOf(v);
    }
}
