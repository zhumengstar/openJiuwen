/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.runtime;

import java.util.concurrent.CompletableFuture;

/** Explicit injection point for extensions that need live gateway services. */
public interface GatewayRuntimeAware {
    CompletableFuture<Void> bindGatewayRuntime(GatewayRuntime runtime);

    default CompletableFuture<Void> unbindGatewayRuntime() {
        return CompletableFuture.completedFuture(null);
    }
}
