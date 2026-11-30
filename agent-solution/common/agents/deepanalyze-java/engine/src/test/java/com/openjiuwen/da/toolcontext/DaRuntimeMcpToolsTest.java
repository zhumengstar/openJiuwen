/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.compat.DaRuntimeConfig;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * DaRuntimeMcpTools 指纹面单测：携带指纹优先、自算指纹稳定且对配置变化敏感、
 * 参数键序无关（规范化排序）。
 *
 * @since 0.1.4
 */
class DaRuntimeMcpToolsTest {
    @Test
    void fingerprintOf_carriedFingerprint_usedAsIs() {
        // Given：调用方携带指纹
        DaRuntimeConfig snapshot = new DaRuntimeConfig(1, null, null, "ts-fingerprint-1",
                List.of(Map.of("serverId", "search")), null);
        // When / Then：不自算
        assertThat(DaRuntimeMcpTools.fingerprintOf(snapshot)).isEqualTo("ts-fingerprint-1");
    }

    @Test
    void fingerprintOf_sameServers_stableRegardlessOfParamKeyOrder() {
        // Given：两份参数键序不同的同值快照
        DaRuntimeConfig first = new DaRuntimeConfig(1, null, null, null,
                List.of(Map.of("serverId", "search", "serverPath", "http://mcp.local/sse",
                        "clientType", "sse", "params", Map.of("a", "1", "b", "2"))), null);
        DaRuntimeConfig second = new DaRuntimeConfig(1, null, null, null,
                List.of(Map.of("serverId", "search", "serverPath", "http://mcp.local/sse",
                        "clientType", "sse", "params", Map.of("b", "2", "a", "1"))), null);
        // When / Then：规范化排序后指纹一致
        assertThat(DaRuntimeMcpTools.fingerprintOf(first))
                .isEqualTo(DaRuntimeMcpTools.fingerprintOf(second));
    }

    @Test
    void fingerprintOf_configChanged_fingerprintChanges() {
        // Given：serverPath 变更
        DaRuntimeConfig before = new DaRuntimeConfig(1, null, null, null,
                List.of(Map.of("serverId", "search", "serverPath", "http://mcp.local/sse")), null);
        DaRuntimeConfig after = new DaRuntimeConfig(1, null, null, null,
                List.of(Map.of("serverId", "search", "serverPath", "http://mcp.local/sse2")), null);
        // When / Then：指纹敏感于配置内容
        assertThat(DaRuntimeMcpTools.fingerprintOf(before))
                .isNotEqualTo(DaRuntimeMcpTools.fingerprintOf(after));
    }
}
