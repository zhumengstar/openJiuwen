/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.lifecycle;

import java.util.concurrent.CompletableFuture;

/** Receives connection events before application frames are accepted. */
@FunctionalInterface
public interface ChannelLifecycleListener {
    CompletableFuture<Void> onEvent(ChannelSessionEvent event, ChannelSessionContext context);
}
