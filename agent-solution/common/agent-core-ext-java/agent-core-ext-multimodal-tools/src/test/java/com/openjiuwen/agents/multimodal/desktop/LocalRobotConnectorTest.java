/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.desktop;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.openjiuwen.agents.multimodal.MaterialReasons;
import com.openjiuwen.agents.multimodal.ToolOutputs;

import org.junit.jupiter.api.Test;

import java.awt.GraphicsEnvironment;

/**
 * Tests of the local Robot backend; real capture requires a desktop session.
 *
 * @since 0.1.3
 */
class LocalRobotConnectorTest {
    private final LocalRobotConnector connector = new LocalRobotConnector();

    @Test
    void backendNameIsStable() {
        assertThat(connector.describeBackend()).isEqualTo("local-awt-robot");
    }

    @Test
    void headlessEnvironmentFailsExplicitly() {
        assumeTrue(GraphicsEnvironment.isHeadless());
        assertThatThrownBy(() -> connector.screenshot("local", 0)).isInstanceOf(DesktopEnvironmentException.class)
                .extracting(ex -> (ToolOutputs.as(ex, DesktopEnvironmentException.class)).getReason())
                .isEqualTo(MaterialReasons.ENVIRONMENT_UNAVAILABLE);
    }

    @Test
    void realSessionProducesPngCapture() throws Exception {
        assumeFalse(GraphicsEnvironment.isHeadless());
        DesktopScreenshotResult result = connector.screenshot("local", 0);
        assertThat(result.width()).isPositive();
        assertThat(result.height()).isPositive();
        assertThat(result.machineId()).contains("@");
        assertThat(result.capturedAt()).isNotNull();
        byte[] magic = new byte[]{(byte) 0x89, 'P', 'N', 'G'};
        assertThat(result.pngBytes()).startsWith(magic);
    }

    @Test
    void screenIdOutOfRangeFails() {
        assumeFalse(GraphicsEnvironment.isHeadless());
        assertThatThrownBy(() -> connector.screenshot("local", 999)).isInstanceOf(DesktopEnvironmentException.class)
                .extracting(ex -> (ToolOutputs.as(ex, DesktopEnvironmentException.class)).getReason())
                .isEqualTo(MaterialReasons.CONTENT_INVALID);
    }
}
