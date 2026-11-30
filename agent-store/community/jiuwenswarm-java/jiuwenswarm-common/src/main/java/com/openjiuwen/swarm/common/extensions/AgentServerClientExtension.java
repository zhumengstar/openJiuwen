/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.extensions;

/** Type-safe extension wrapper for an agent-server client implementation. */
public interface AgentServerClientExtension<T> extends BaseExtension {
    T getClient();
}
