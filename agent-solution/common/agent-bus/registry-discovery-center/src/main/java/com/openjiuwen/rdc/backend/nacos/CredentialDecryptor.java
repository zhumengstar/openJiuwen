/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.backend.nacos;

/**
 * Decrypts configured Nacos credentials at runtime (FEAT-048 L2 §3.5 gate,
 * moved up from agent-registry-nacos). Plaintext may pass through; ciphertext
 * formats are deployment-defined.
 *
 * @since 0.1.0 (2026)
 */
@FunctionalInterface
public interface CredentialDecryptor {
    /**
     * Decrypts a configured value.
     *
     * @param configuredValue configured username/password (plain or cipher)
     * @return plaintext value for Nacos client
     * @throws IllegalArgumentException when ciphertext cannot be decrypted
     */
    String decrypt(String configuredValue);

    /**
     * Pass-through decryptor (development / already-plain values).
     *
     * @return identity decryptor
     */
    static CredentialDecryptor identity() {
        return configuredValue -> configuredValue;
    }
}
