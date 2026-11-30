/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.tui;

/**
 * Raised when a path is not a safe, inspectable HarmonyOS project.
 *
 * <p>Mirrors Python's {@code HarmonyOSProjectError(ValueError)}.
 *
 * @since 0.2.5
 */
public class HarmonyosProjectError extends RuntimeException {

    public HarmonyosProjectError(String message) {
        super(message);
    }

    public HarmonyosProjectError(String message, Throwable cause) {
        super(message, cause);
    }
}
