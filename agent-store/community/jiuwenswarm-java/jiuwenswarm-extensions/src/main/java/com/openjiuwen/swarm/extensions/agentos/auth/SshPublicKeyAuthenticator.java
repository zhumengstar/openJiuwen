/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.agentos.auth;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Authenticates SSH public-key fingerprints using {@link KeyRegistry}. */
public final class SshPublicKeyAuthenticator implements CredentialAuthenticator {
    private final KeyRegistry registry;

    public SshPublicKeyAuthenticator(KeyRegistry registry) { this.registry = registry; }
    public KeyRegistry getRegistry() { return registry; }

    public AuthResult verify(String fingerprint, String username) {
        String fp = fingerprint == null ? "" : fingerprint.strip();
        String user = username == null ? "" : username.strip();
        if (fp.isEmpty()) return AuthResult.failure("缺少 SSH fingerprint", "MISSING_FINGERPRINT");
        KeyRegistryEntry entry = registry.lookup(fp).orElse(null);
        if (entry == null) return AuthResult.failure("未登记的 SSH 公钥", "UNKNOWN_FINGERPRINT");
        if (!user.isEmpty() && !user.equals(entry.username())) {
            return new AuthResult(false, "", "SSH username 与登记身份不一致",
                    Map.of("error_code", "USERNAME_MISMATCH", "expected_username", entry.username()));
        }
        Map<String, Object> extensions = new LinkedHashMap<>();
        extensions.put("username", entry.username());
        extensions.put("auth_method", "ssh_public_key");
        extensions.put("source", entry.source());
        extensions.put("session_id", entry.sessionId());
        extensions.put("fingerprint", entry.fingerprint());
        return AuthResult.success(entry.userId(), extensions);
    }

    @Override
    public CompletableFuture<AuthResult> authenticate(AuthContext context) {
        return CompletableFuture.completedFuture(verify(
                String.valueOf(context.credentials().getOrDefault("fingerprint", "")),
                String.valueOf(context.credentials().getOrDefault("username", ""))));
    }
}
