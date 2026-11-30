/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.security;

/**
 * Holder for the default {@link CryptoProvider}.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.security.base_crypto} module-level {@code set_crypto_provider} /
 * {@code get_crypto_provider} pair (module-global state).
 *
 * <p>Separated into its own holder class (rather than static methods on the interface) to mirror the Python
 * module-level function namespace and keep the provider interface clean. The holder field is {@code volatile}
 * for basic thread-safety (an improvement over Python's bare module global).
 *
 * <p>Passing {@code null} to {@link #setCryptoProvider(CryptoProvider)} clears the provider, matching Python's
 * silent acceptance of {@code None} to reset.
 *
 * @since 0.2.0
 */
public final class CryptoProviders {

    private static volatile CryptoProvider defaultProvider;

    private CryptoProviders() {
    }

    /**
     * Register (or clear) the default crypto provider.
     *
     * @param provider provider, or {@code null} to clear
     * @since 0.2.0
     */
    public static void setCryptoProvider(CryptoProvider provider) {
        defaultProvider = provider;
    }

    /**
     * @return the registered default provider, or {@code null} if none set
     * @since 0.2.0
     */
    public static CryptoProvider getCryptoProvider() {
        return defaultProvider;
    }
}
