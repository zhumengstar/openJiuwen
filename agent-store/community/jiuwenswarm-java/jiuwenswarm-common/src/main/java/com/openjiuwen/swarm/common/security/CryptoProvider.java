/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.security;

/**
 * Pluggable crypto-provider abstraction.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.security.base_crypto.CryptoProvider} {@code Protocol}. A default provider
 * can be registered via {@link CryptoProviders#setCryptoProvider(CryptoProvider)} and retrieved via
 * {@link CryptoProviders#getCryptoProvider()}; the {@code common} layer never hard-depends on any concrete
 * implementation.
 *
 * @since 0.2.0
 */
public interface CryptoProvider {

    /**
     * Encrypt a plaintext string.
     *
     * @param plaintext plaintext
     * @param kwargs extra keyword arguments (mirrors Python {@code **kwargs}); implementations may ignore
     * @return ciphertext
     * @since 0.2.0
     */
    String encrypt(String plaintext, Object... kwargs);

    /**
     * Decrypt a ciphertext string.
     *
     * @param ciphertext ciphertext
     * @param kwargs extra keyword arguments (mirrors Python {@code **kwargs}); implementations may ignore
     * @return plaintext
     * @since 0.2.0
     */
    String decrypt(String ciphertext, Object... kwargs);
}
