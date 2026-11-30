/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowmcp;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * Runtime auth header allow-list / CRLF sanitization for MCP client wrapper.
 *
 * @since 2026-08-28
 */
class RuntimeAwareMcpClientTest {
    @Test
    void extractsAllowedHeadersAndStripsCrlf() {
        Map<String, String> headers =
                RuntimeAwareMcpClient.extractRuntimeHeaders(
                        Map.of(
                                "runtime_auth",
                                Map.of(
                                        "headers",
                                        Map.of(
                                                "Authorization",
                                                "Bearer tok\r\ninject",
                                                "X-Custom-Auth",
                                                "ok",
                                                "Host",
                                                "evil.example",
                                                "Transfer-Encoding",
                                                "chunked",
                                                "Content-Type",
                                                "application/json"))));

        assertThat(headers)
                .containsEntry("Authorization", "Bearer tokinject")
                .containsEntry("X-Custom-Auth", "ok")
                .doesNotContainKeys("Host", "Transfer-Encoding", "Content-Type");
    }

    @Test
    void rejectsDeniedAndNonAllowlistedNames() {
        assertThat(RuntimeAwareMcpClient.isAllowedRuntimeHeader("Authorization")).isTrue();
        assertThat(RuntimeAwareMcpClient.isAllowedRuntimeHeader("X-Api-Key")).isTrue();
        assertThat(RuntimeAwareMcpClient.isAllowedRuntimeHeader("Api-Key")).isTrue();
        assertThat(RuntimeAwareMcpClient.isAllowedRuntimeHeader("Cookie")).isTrue();
        assertThat(RuntimeAwareMcpClient.isAllowedRuntimeHeader("Host")).isFalse();
        assertThat(RuntimeAwareMcpClient.isAllowedRuntimeHeader("Content-Type")).isFalse();
    }
}
