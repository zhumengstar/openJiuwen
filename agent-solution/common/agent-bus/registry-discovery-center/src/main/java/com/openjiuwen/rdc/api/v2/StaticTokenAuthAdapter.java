/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.api.v2;

import jakarta.servlet.http.HttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Static bearer-token authentication adapter (FEAT-048 L2 §3.4): compares the
 * {@code Authorization: Bearer} token against the configured secret in
 * constant time. A configured {@code ENC(...)} token requires a bound
 * {@link TokenCipher} at startup — the adapter fails fast rather than
 * serving an encrypted literal.
 *
 * @since 0.1.0 (2026)
 */
public class StaticTokenAuthAdapter implements RegistryAuthAdapter {
    private static final String BEARER_PREFIX = "Bearer ";

    private static final String ENC_PREFIX = "ENC(";

    private final byte[] expectedToken;

    /**
     * Builds the adapter from the configured secret.
     *
     * @param configuredToken the plaintext or {@code ENC(...)} secret; blank
     *        fails startup so a silently-open API cannot ship
     * @param cipher the token cipher, required only for {@code ENC(...)}
     *        secrets
     */
    public StaticTokenAuthAdapter(String configuredToken, TokenCipher cipher) {
        if (configuredToken == null || configuredToken.isBlank()) {
            throw new IllegalStateException("openjiuwen.registry.auth.token must be configured "
                    + "(blank token would leave the unified API open)");
        }
        String resolved = configuredToken;
        if (resolved.startsWith(ENC_PREFIX)) {
            if (cipher == null) {
                throw new IllegalStateException("openjiuwen.registry.auth.token is ENC(...) "
                        + "but no TokenCipher bean is bound to decrypt it");
            }
            resolved = cipher.decrypt(resolved);
        }
        this.expectedToken = resolved.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public AuthResult authenticate(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith(BEARER_PREFIX)) {
            return new AuthResult(false, "missing or malformed Authorization bearer header");
        }
        String supplied = header.substring(BEARER_PREFIX.length()).trim();
        boolean match = MessageDigest.isEqual(expectedToken, supplied.getBytes(StandardCharsets.UTF_8));
        return match ? new AuthResult(true, null) : new AuthResult(false, "bearer token mismatch");
    }
}
