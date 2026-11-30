/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.handler;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.compat.DaRuntimeConfig;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * DaRuntimeConfigRegistry 单测：建档/解析/销档与同键覆盖语义。
 *
 * @since 0.1.4
 */
class DaRuntimeConfigRegistryTest {
    @Test
    void registerThenResolve_returnsSnapshot() {
        // Given / When：建档
        DaRuntimeConfig snapshot = new DaRuntimeConfig(1, "tenant-a", "c1", "fp",
                List.of(Map.of("serverId", "search")), null);
        DaRuntimeConfigRegistry.register("c1", snapshot);
        // Then：可解析；销档后为空
        assertThat(DaRuntimeConfigRegistry.resolve("c1")).contains(snapshot);
        DaRuntimeConfigRegistry.unregister("c1");
        assertThat(DaRuntimeConfigRegistry.resolve("c1")).isEmpty();
    }

    @Test
    void register_sameConversationTwice_latestWins() {
        // Given：同会话两次建档（重跑以最新请求快照为准）
        DaRuntimeConfig stale = new DaRuntimeConfig(1, null, null, "fp-old", null, null);
        DaRuntimeConfig fresh = new DaRuntimeConfig(1, null, null, "fp-new", null, null);
        DaRuntimeConfigRegistry.register("c2", stale);
        DaRuntimeConfigRegistry.register("c2", fresh);
        // When / Then
        assertThat(DaRuntimeConfigRegistry.resolve("c2")).contains(fresh);
        DaRuntimeConfigRegistry.unregister("c2");
    }

    @Test
    void resolve_unregistered_empty() {
        assertThat(DaRuntimeConfigRegistry.resolve("c-never")).isEmpty();
    }
}
