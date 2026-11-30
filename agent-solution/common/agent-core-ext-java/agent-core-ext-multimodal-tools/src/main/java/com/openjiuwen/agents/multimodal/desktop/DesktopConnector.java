/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.desktop;

/**
 * Backend contract for desktop capture and, in later increments, basic actions.
 *
 * <p>Operations on one connection run serially; the tool layer enforces ordering.
 * A backend without a real session must fail with {@code ENVIRONMENT_UNAVAILABLE}
 * instead of returning placeholder successes. Action methods (click, type, key,
 * scroll) arrive with the remote connector decision and are deliberately absent
 * from this first increment.</p>
 *
 * @since 0.1.3
 */
public interface DesktopConnector {
    /**
     * Capture one screen of the connected desktop.
     *
     * @param connectionId connection identity owned by the caller
     * @param screenId     zero based screen index
     * @return real capture result with provenance metadata
     * @throws DesktopEnvironmentException with a structured reason when capture is impossible
     */
    DesktopScreenshotResult screenshot(String connectionId, int screenId) throws DesktopEnvironmentException;

    /**
     * Describe the backend for diagnostics.
     *
     * @return short stable backend name
     */
    String describeBackend();

    /**
     * Release resources of one connection. The default local backend keeps nothing.
     *
     * @param connectionId connection to close
     */
    default void close(String connectionId) {
    }
}
