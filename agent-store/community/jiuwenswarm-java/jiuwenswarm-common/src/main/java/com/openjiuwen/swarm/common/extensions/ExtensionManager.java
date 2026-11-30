/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.extensions;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Discovers, initializes and shuts down extensions. */
public interface ExtensionManager extends AutoCloseable {
    CompletableFuture<Void> loadAllExtensions();
    CompletableFuture<Void> shutdownAllExtensions();
    List<ExtensionMetadata> listExtensions();

    /** Return the latest deterministic load report. */
    default ExtensionLoadReport getLoadReport() {
        return ExtensionLoadReport.empty();
    }

    @Override
    default void close() {
        shutdownAllExtensions().join();
    }
}
