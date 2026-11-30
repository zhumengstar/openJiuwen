/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.versatile.controller.handoff.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link A2AGatewayProperties} defaults.
 *
 * @since 0.1.0
 */
class A2AGatewayPropertiesTest {
    @Test
    void defaultsMatchGatewayUrlConvention() {
        A2AGatewayProperties props = new A2AGatewayProperties();

        assertThat(props.isEnabled()).isFalse();
        assertThat(props.getBaseUrl()).isNull();
        assertThat(props.getJsonRpcPath()).isEqualTo("/a2a/{agentCard}");
        assertThat(props.getCallTimeoutSeconds()).isEqualTo(300L);
        assertThat(props.getToken()).isNull();
        assertThat(props.getUseridSourceHeader()).isEqualTo("userid");
    }

    @Test
    void settersOverrideDefaults() {
        A2AGatewayProperties props = new A2AGatewayProperties();
        props.setEnabled(true);
        props.setBaseUrl("http://gateway.example.com:8080");
        props.setJsonRpcPath("/custom/{agentCard}");
        props.setCallTimeoutSeconds(30L);
        props.setToken("test");
        props.setUseridSourceHeader("x-custom-uid");

        assertThat(props.isEnabled()).isTrue();
        assertThat(props.getBaseUrl()).isEqualTo("http://gateway.example.com:8080");
        assertThat(props.getJsonRpcPath()).isEqualTo("/custom/{agentCard}");
        assertThat(props.getCallTimeoutSeconds()).isEqualTo(30L);
        assertThat(props.getToken()).isEqualTo("test");
        assertThat(props.getUseridSourceHeader()).isEqualTo("x-custom-uid");
    }
}
