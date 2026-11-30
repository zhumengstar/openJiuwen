/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.security;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link CryptoProviders} set/get/clear lifecycle.
 */
class CryptoProvidersTest {

    @Test
    void getCryptoProvider_initiallyNull() {
        // Clear any state from prior tests
        CryptoProviders.setCryptoProvider(null);
        assertNull(CryptoProviders.getCryptoProvider());
    }

    @Test
    void setCryptoProvider_setsAndGets() {
        CryptoProviders.setCryptoProvider(null);
        CryptoProvider provider = new CryptoProvider() {
            @Override
            public String encrypt(String plaintext, Object... kwargs) {
                return plaintext;
            }

            @Override
            public String decrypt(String ciphertext, Object... kwargs) {
                return ciphertext;
            }
        };
        CryptoProviders.setCryptoProvider(provider);
        assertSame(provider, CryptoProviders.getCryptoProvider());
    }

    @Test
    void setCryptoProvider_nullClearsProvider() {
        CryptoProvider provider = new CryptoProvider() {
            @Override
            public String encrypt(String plaintext, Object... kwargs) {
                return plaintext;
            }

            @Override
            public String decrypt(String ciphertext, Object... kwargs) {
                return ciphertext;
            }
        };
        CryptoProviders.setCryptoProvider(provider);
        assertNotNull(CryptoProviders.getCryptoProvider());

        // Clear with null — matching Python's silent acceptance of None
        CryptoProviders.setCryptoProvider(null);
        assertNull(CryptoProviders.getCryptoProvider());
    }

    @Test
    void setCryptoProvider_replacesPrevious() {
        CryptoProvider first = new CryptoProvider() {
            @Override
            public String encrypt(String plaintext, Object... kwargs) {
                return plaintext;
            }

            @Override
            public String decrypt(String ciphertext, Object... kwargs) {
                return ciphertext;
            }
        };
        CryptoProvider second = new CryptoProvider() {
            @Override
            public String encrypt(String plaintext, Object... kwargs) {
                return plaintext;
            }

            @Override
            public String decrypt(String ciphertext, Object... kwargs) {
                return ciphertext;
            }
        };
        CryptoProviders.setCryptoProvider(first);
        assertSame(first, CryptoProviders.getCryptoProvider());
        CryptoProviders.setCryptoProvider(second);
        assertSame(second, CryptoProviders.getCryptoProvider());
    }

    @AfterEach
    void cleanup() {
        CryptoProviders.setCryptoProvider(null);
    }
}
