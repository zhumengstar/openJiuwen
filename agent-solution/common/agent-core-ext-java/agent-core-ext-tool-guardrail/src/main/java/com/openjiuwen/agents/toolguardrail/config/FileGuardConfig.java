/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.config;

import java.util.Objects;

/**
 * Read and write decisions for one guarded path prefix.
 *
 * <p>The path is a field rather than a collection key on purpose. Configuration systems mangle keys
 * that contain separators — a path used as a key comes back with its slashes and dots eaten — and a
 * host that wants layered overrides needs a stable, well-behaved key of its own choosing.</p>
 *
 * <p>The execute axis is not exposed: it is rarely configured per path and the engine's own default
 * covers it. Leaving an axis null means "no opinion", and the engine falls back to its default for
 * that axis.</p>
 *
 * @param path guarded path prefix
 * @param read decision for reads, null when unset
 * @param write decision for writes, null when unset
 * @since 0.1.2
 */
public record FileGuardConfig(String path, String read, String write) {
    /**
     * Canonical constructor: validates the path and the axes that are set.
     *
     * @since 0.1.2
     */
    public FileGuardConfig {
        Objects.requireNonNull(path, "fileGuard[].path");
        if (path.isBlank()) {
            throw new IllegalArgumentException("fileGuard[].path: must not be blank");
        }
        read = read == null ? null : GuardrailLevels.require(read, "fileGuard[" + path + "].read");
        write = write == null ? null : GuardrailLevels.require(write, "fileGuard[" + path + "].write");
    }
}
