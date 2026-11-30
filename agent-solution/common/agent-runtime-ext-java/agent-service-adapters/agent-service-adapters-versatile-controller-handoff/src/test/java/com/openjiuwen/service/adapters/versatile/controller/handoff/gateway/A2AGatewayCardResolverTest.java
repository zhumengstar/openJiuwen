/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.versatile.controller.handoff.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.versatile.controller.handoff.autoconfigure.A2AGatewayProperties;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link A2AGatewayCardResolver}.
 *
 * @since 0.1.0
 */
class A2AGatewayCardResolverTest {
    private A2AGatewayProperties props;
    private A2AGatewayCardResolver resolver;

    @BeforeEach
    void setUp() {
        props = new A2AGatewayProperties();
        props.setEnabled(true);
        props.setBaseUrl("https://gateway.example.com");
        props.setJsonRpcPath("/a2a/{agentCard}");
        resolver = new A2AGatewayCardResolver(props);
    }

    @Test
    void resolveCardUrlReturnsEmptyInGatewayMode() {
        assertThat(resolver.resolveCardUrl("agent_card_l2")).isEmpty();
    }

    @Test
    void resolveJsonRpcUrlSubstitutesAgentCardPlaceholder() {
        assertThat(resolver.resolveJsonRpcUrl("agent_card_l2"))
                .isEqualTo("https://gateway.example.com/a2a/agent_card_l2");
    }

    @Test
    void resolveJsonRpcUrlUsesDefaultGatewayConventionWhenNotOverridden() {
        A2AGatewayProperties defaults = new A2AGatewayProperties();
        defaults.setBaseUrl("https://gateway.example.com");
        A2AGatewayCardResolver r = new A2AGatewayCardResolver(defaults);

        assertThat(r.resolveJsonRpcUrl("agent_card_l1"))
                .isEqualTo("https://gateway.example.com/a2a/agent_card_l1");
    }

    @Test
    void resolveJsonRpcUrlAppendsPathWithoutPlaceholderVerbatim() {
        props.setJsonRpcPath("/gateway/a2a/{agentCard}");
        assertThat(resolver.resolveJsonRpcUrl("agent_card_l2"))
                .isEqualTo("https://gateway.example.com/gateway/a2a/agent_card_l2");
    }

    @Test
    void resolveJsonRpcUrlStripsTrailingSlashFromBaseUrl() {
        props.setBaseUrl("https://gateway.example.com/");
        assertThat(resolver.resolveJsonRpcUrl("agent_card_l2"))
                .isEqualTo("https://gateway.example.com/a2a/agent_card_l2");
    }

    @Test
    void supportedReturnsTrueForAnyNonBlankAgentId() {
        assertThat(resolver.supported("agent_card_l2")).isTrue();
        assertThat(resolver.supported("")).isFalse();
        assertThat(resolver.supported(null)).isFalse();
    }

    @Test
    void returnsEmptyWhenBaseUrlNotConfigured() {
        A2AGatewayProperties empty = new A2AGatewayProperties();
        A2AGatewayCardResolver r = new A2AGatewayCardResolver(empty);
        assertThat(r.resolveJsonRpcUrl("agent_card_l2")).isEmpty();
    }
}
