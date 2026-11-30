/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.plugin.loader;

/**
 * Thrown when a plugin JAR embeds classes from a parent-forced package
 * (Cordis kernel, plugin SPI, or {@code agent-core-java} LLM foundation).
 * The plugin loader records this as a FAILED entry and refuses to load
 * the JAR (plan §5.2).
 */
public class ForbiddenEmbeddedPackageException extends RuntimeException {

    public ForbiddenEmbeddedPackageException(String message) {
        super(message);
    }
}