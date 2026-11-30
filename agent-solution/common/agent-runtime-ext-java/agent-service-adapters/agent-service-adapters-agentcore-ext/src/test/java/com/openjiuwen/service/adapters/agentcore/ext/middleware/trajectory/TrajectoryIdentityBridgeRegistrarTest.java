/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.identity.TraceContextCarrier;
import com.openjiuwen.service.spec.ext.trajectory.TrajectoryIdentityBridge;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * identityBridgeRegistrar 的单元测试（issue !203 装配侧）：bus 入口标识经静态桥写入
 * carrier——traceId 唯一源、缺失降级生成+标记、既有条目不被覆盖。
 */
class TrajectoryIdentityBridgeRegistrarTest {
    private final TraceContextCarrier carrier = TraceContextCarrier.create(3600L);

    @AfterEach
    void clearBridge() {
        TrajectoryIdentityBridge.clear();
    }

    @Test
    void envelopeTraceIdIsBoundAsSingleSource() {
        new TrajectoryLinkAutoConfiguration().identityBridgeRegistrar(carrier);
        TrajectoryIdentityBridge.bind(new TrajectoryIdentityBridge.IngressIdentity(
                "conv-1", "trace-bus", "tenant-1", "bus"));
        assertThat(carrier.find("conv-1")).isPresent();
        assertThat(carrier.find("conv-1").get().getTraceId()).isEqualTo("trace-bus");
        assertThat(carrier.find("conv-1").get().isDegraded()).isFalse();
        assertThat(carrier.find("conv-1").get().getIngressChannel()).isEqualTo("bus");
        assertThat(carrier.find("conv-1").get().getTenantId()).isEqualTo("tenant-1");
    }

    @Test
    void missingTraceIdDegradesWithFlag() {
        new TrajectoryLinkAutoConfiguration().identityBridgeRegistrar(carrier);
        TrajectoryIdentityBridge.bind(new TrajectoryIdentityBridge.IngressIdentity(
                "conv-2", null, "tenant-1", "bus"));
        assertThat(carrier.find("conv-2")).isPresent();
        assertThat(carrier.find("conv-2").get().getTraceId()).matches("[0-9a-f]{32}");
        assertThat(carrier.find("conv-2").get().isDegraded()).isTrue();
    }

    @Test
    void existingEntryIsNotOverwritten() {
        new TrajectoryLinkAutoConfiguration().identityBridgeRegistrar(carrier);
        TrajectoryIdentityBridge.bind(new TrajectoryIdentityBridge.IngressIdentity(
                "conv-3", "trace-first", "tenant-1", "bus"));
        TrajectoryIdentityBridge.bind(new TrajectoryIdentityBridge.IngressIdentity(
                "conv-3", "trace-second", "tenant-2", "bus"));
        assertThat(carrier.find("conv-3").get().getTraceId()).isEqualTo("trace-first");
        assertThat(carrier.find("conv-3").get().getTenantId()).isEqualTo("tenant-1");
    }
}
