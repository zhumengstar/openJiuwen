/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.extensions;

/** Gateway extension event names, including the Python-compatible scope. */
public final class GatewayHookEvents {
    public static final String GATEWAY_STARTED = "gateway:gateway_started";
    public static final String GATEWAY_STOPPED = "gateway:gateway_stopped";
    public static final String BEFORE_CHAT_REQUEST = "gateway:before_chat_request";

    private GatewayHookEvents() {
    }
}
