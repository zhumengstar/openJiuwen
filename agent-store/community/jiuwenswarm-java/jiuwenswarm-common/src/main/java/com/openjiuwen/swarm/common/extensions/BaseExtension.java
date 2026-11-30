/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.extensions;

import java.util.concurrent.CompletableFuture;

/** Common lifecycle contract for every Java extension. */
public interface BaseExtension extends AutoCloseable {
    ExtensionMetadata getMetadata();

    default CompletableFuture<Void> initialize(ExtensionConfig config) {
        return CompletableFuture.completedFuture(null);
    }

    default CompletableFuture<Void> shutdown() {
        return CompletableFuture.completedFuture(null);
    }

    @Override
    default void close() {
        shutdown().join();
    }
}
