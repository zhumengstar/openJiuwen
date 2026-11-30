/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.testing;

import com.openjiuwen.agents.sandbox.launcher.ConnectLauncher;
import com.openjiuwen.agents.sandbox.registry.ExternalSandboxes;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.ContainerScope;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.config.SandboxIsolationConfig;
import com.openjiuwen.core.sysop.config.SandboxLauncherConfig;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;

/**
 * Builders and helpers shared by the tests.
 *
 * @since 0.1.3
 */
public final class Sandboxes {
    private Sandboxes() {
    }

    /**
     * Builds a CUSTOM scoped gateway configuration for the connect launcher.
     *
     * @param sandboxType registered sandbox type
     * @param customId isolation identity, unique per test class
     * @param extraParams connector parameters; {@code sandbox_id} defaults to {@code local}
     * @return gateway configuration
     */
    public static SandboxGatewayConfig customConfig(String sandboxType, String customId,
            Map<String, Object> extraParams) {
        Map<String, Object> extra = new LinkedHashMap<>(extraParams);
        extra.putIfAbsent("sandbox_id", "local");
        return SandboxGatewayConfig.builder()
                .isolation(SandboxIsolationConfig.builder().containerScope(ContainerScope.CUSTOM).customId(customId)
                        .build())
                .launcherConfig(SandboxLauncherConfig.builder().launcherType(ConnectLauncher.LAUNCHER_TYPE)
                        .sandboxType(sandboxType).extraParams(extra).build())
                .build();
    }

    /**
     * Builds a sandbox mode system operation over the local shell connector.
     *
     * @param customId isolation identity, unique per test class
     * @return system operation
     */
    public static SysOperation localSysOperation(String customId) {
        ExternalSandboxes.registerAll();
        SandboxGatewayConfig config = customConfig(LocalShellConnectorFactory.SANDBOX_TYPE, customId, Map.of());
        return new SysOperation(SysOperationCard.builder().id("op-" + customId).mode(OperationMode.SANDBOX)
                .gatewayConfig(config).build());
    }

    /**
     * Collects a publisher.
     *
     * @param publisher publisher
     * @param <T> item type
     * @return all items
     */
    public static <T> List<T> collect(Flow.Publisher<T> publisher) {
        CompletableFuture<List<T>> result = com.openjiuwen.agents.sandbox.support.Publishers.collect(publisher);
        return result.join();
    }
}
