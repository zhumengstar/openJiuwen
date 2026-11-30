/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.extensions;

/** Type-safe extension wrapper for an external-agent service. */
public interface ThirdAgentExtension<T> extends BaseExtension {
    T getThirdAgent();
}
