/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.plugin.loader;

/**
 * Thrown when a plugin JAR's {@code plugin.yaml} is missing a required
 * field, has the wrong shape, or declares an unsupported {@code api-version}.
 * The {@code JarPluginLoader} catches this per JAR and records a FAILED
 * result in the {@link com.openjiuwen.swarm.plugin.spi.PluginLoadReport}.
 */
public class PluginManifestException extends RuntimeException {

    public PluginManifestException(String message) {
        super(message);
    }

    public PluginManifestException(String message, Throwable cause) {
        super(message, cause);
    }
}