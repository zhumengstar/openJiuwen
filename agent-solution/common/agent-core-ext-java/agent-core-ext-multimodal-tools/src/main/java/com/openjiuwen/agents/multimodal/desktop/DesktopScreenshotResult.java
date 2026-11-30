/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.desktop;

import java.time.Instant;

/**
 * One real desktop capture with its provenance metadata.
 *
 * @param connectionId connection the capture ran on
 * @param machineId    target machine identifier
 * @param screenId     captured screen index
 * @param width        capture width in screen pixels
 * @param height       capture height in screen pixels
 * @param capturedAt   capture completion time
 * @param pngBytes     lossless PNG capture bytes
 * @since 0.1.3
 */
public record DesktopScreenshotResult(String connectionId, String machineId, int screenId, int width, int height,
        Instant capturedAt, byte[] pngBytes) {
}
