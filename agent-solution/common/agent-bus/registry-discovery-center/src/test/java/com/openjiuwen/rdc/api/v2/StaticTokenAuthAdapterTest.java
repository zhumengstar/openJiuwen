/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.api.v2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.rdc.api.v2.RegistryAuthAdapter.AuthResult;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * Unit tests for the static-token authentication adapter (FEAT-048 L2
 * §3.4): constant-time bearer comparison and ENC(...) fail-fast binding.
 *
 * @since 0.1.0 (2026)
 */
class StaticTokenAuthAdapterTest {
    private static final String TOKEN = "unit-test-token";

    @Test
    void matching_bearer_token_authenticates() {
        StaticTokenAuthAdapter adapter = new StaticTokenAuthAdapter(TOKEN, null);

        AuthResult result = adapter.authenticate(request("Bearer " + TOKEN));

        assertThat(result.authenticated()).isTrue();
    }

    @Test
    void wrong_or_missing_token_is_rejected() {
        StaticTokenAuthAdapter adapter = new StaticTokenAuthAdapter(TOKEN, null);

        assertThat(adapter.authenticate(request("Bearer wrong")).authenticated()).isFalse();
        assertThat(adapter.authenticate(request("Basic dXNlcjpwYXNz")).authenticated()).isFalse();
        assertThat(adapter.authenticate(request(null)).authenticated()).isFalse();
    }

    @Test
    void blank_configured_token_fails_startup() {
        assertThatThrownBy(() -> new StaticTokenAuthAdapter("", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("openjiuwen.registry.auth.token");
    }

    @Test
    void encrypted_token_without_cipher_fails_startup() {
        assertThatThrownBy(() -> new StaticTokenAuthAdapter("ENC(ciphertext)", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("TokenCipher");
    }

    @Test
    void encrypted_token_with_cipher_decrypts_before_comparison() {
        StaticTokenAuthAdapter adapter = new StaticTokenAuthAdapter("ENC(ciphertext)", value -> TOKEN);

        assertThat(adapter.authenticate(request("Bearer " + TOKEN)).authenticated()).isTrue();
    }

    private static MockHttpServletRequest request(String authorization) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        if (authorization != null) {
            request.addHeader("Authorization", authorization);
        }
        return request;
    }
}
