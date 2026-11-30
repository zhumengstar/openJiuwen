/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.api.v2;

/**
 * Decrypts an {@code ENC(...)} configuration secret (FEAT-048 L2 §3.4). The
 * production binding lives with the platform's KMS integration; when no bean
 * is bound, encrypted tokens fail startup instead of being served raw.
 *
 * @since 0.1.0 (2026)
 */
public interface TokenCipher {
    /**
     * Decrypts one encrypted configuration value.
     *
     * @param encryptedValue the value in {@code ENC(...)} form
     * @return the plaintext secret
     */
    String decrypt(String encryptedValue);
}
