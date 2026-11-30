/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.nacos;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Default decryptor supporting {@code ENC(<base64-utf8>)} ciphertext and
 * plaintext pass-through (moved up from agent-registry-nacos). Platforms may
 * replace this bean with a KMS-backed implementation.
 *
 * @since 0.1.0 (2026)
 */
public final class EncPrefixCredentialDecryptor implements CredentialDecryptor {
    private static final String PREFIX = "ENC(";

    private static final String SUFFIX = ")";

    private final boolean requireEncrypted;

    /**
     * Creates a decryptor with optional ENC-only enforcement.
     *
     * @param requireEncrypted when true, reject values that are not {@code ENC(...)}
     */
    public EncPrefixCredentialDecryptor(boolean requireEncrypted) {
        this.requireEncrypted = requireEncrypted;
    }

    @Override
    public String decrypt(String configuredValue) {
        if (configuredValue == null || configuredValue.isBlank()) {
            return configuredValue;
        }
        String trimmed = configuredValue.trim();
        if (isEnc(trimmed)) {
            String payload = trimmed.substring(PREFIX.length(), trimmed.length() - SUFFIX.length());
            try {
                byte[] decoded = Base64.getDecoder().decode(payload);
                return new String(decoded, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException(
                        "Invalid ENC(...) credential payload — check platform key/config (value redacted)", ex);
            }
        }
        if (requireEncrypted) {
            throw new IllegalArgumentException(
                    "openjiuwen.registry.nacos.credentials.encrypted=true but value is not ENC(...); "
                            + "refusing unencrypted credential (value redacted)");
        }
        return trimmed;
    }

    static boolean isEnc(String value) {
        return value != null && value.startsWith(PREFIX) && value.endsWith(SUFFIX)
                && value.length() > PREFIX.length() + SUFFIX.length();
    }
}
