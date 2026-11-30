/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.web;

import com.openjiuwen.swarm.common.schema.Message;

import java.util.concurrent.CompletableFuture;

/** Asynchronous inbound dispatch contract used before Web-local RPC handling. */
@FunctionalInterface
public interface WebInboundDispatcher {
    CompletableFuture<WebInboundDisposition> dispatch(Message message);
}
