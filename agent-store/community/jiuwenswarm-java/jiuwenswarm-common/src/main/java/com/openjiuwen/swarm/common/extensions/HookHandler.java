/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.extensions;

import java.util.concurrent.CompletableFuture;

/** Asynchronous extension hook. Context objects are mutable by contract. */
@FunctionalInterface
public interface HookHandler {
    CompletableFuture<Void> handle(Object context);
}
