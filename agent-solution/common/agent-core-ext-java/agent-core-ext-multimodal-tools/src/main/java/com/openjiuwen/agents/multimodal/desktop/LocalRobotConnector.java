/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.desktop;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;
import com.openjiuwen.agents.multimodal.preprocess.ImageEncoder;

import java.awt.AWTException;
import java.awt.GraphicsDevice;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.image.BufferedImage;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Instant;

/**
 * Local single-machine desktop backend built on {@code java.awt.Robot}.
 *
 * <p>Covers the local connection of the desktop contract with zero extra
 * dependencies. Headless environments fail explicitly. Remote or cross-machine
 * connections belong to a runtime-provided connector and are out of scope here.</p>
 *
 * @since 0.1.3
 */
public final class LocalRobotConnector implements DesktopConnector {
    private static final String BACKEND_NAME = "local-awt-robot";

    /**
     * Capture one screen of the local desktop session.
     *
     * @param connectionId local connection identifier echoed in the result
     * @param screenId     zero based screen index
     * @return capture metadata with png bytes
     * @throws DesktopEnvironmentException when headless or when capture or encoding fails
     */
    @Override
    public DesktopScreenshotResult screenshot(String connectionId, int screenId) throws DesktopEnvironmentException {
        if (GraphicsEnvironment.isHeadless()) {
            throw new DesktopEnvironmentException(MaterialReasons.ENVIRONMENT_UNAVAILABLE, "headless 环境没有桌面会话, 无法截图");
        }
        GraphicsDevice device = selectScreen(screenId);
        Rectangle bounds = device.getDefaultConfiguration().getBounds();
        try {
            Robot robot = new Robot(device);
            BufferedImage capture = robot.createScreenCapture(bounds);
            byte[] png = ImageEncoder.writePng(capture);
            return new DesktopScreenshotResult(connectionId, machineId(), screenId, capture.getWidth(),
                    capture.getHeight(), Instant.now(), png);
        } catch (AWTException ex) {
            throw new DesktopEnvironmentException(MaterialReasons.ENVIRONMENT_UNAVAILABLE,
                    "无法建立桌面捕获: " + ex.getMessage(), ex);
        } catch (ImageMaterialException ex) {
            throw new DesktopEnvironmentException(MaterialReasons.IMAGE_PROCESS_FAILED, "截图编码失败: " + ex.getMessage(),
                    ex);
        }
    }

    /**
     * Name the local AWT Robot backend.
     *
     * @return backend identifier
     */
    @Override
    public String describeBackend() {
        return BACKEND_NAME;
    }

    /**
     * Select a screen device by index with explicit bounds checking.
     *
     * @param screenId zero based screen index
     * @return the matching graphics device
     * @throws DesktopEnvironmentException with a structured reason when no device matches
     */
    private GraphicsDevice selectScreen(int screenId) throws DesktopEnvironmentException {
        GraphicsDevice[] devices = GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices();
        if (devices.length == 0) {
            throw new DesktopEnvironmentException(MaterialReasons.ENVIRONMENT_UNAVAILABLE, "未检测到显示设备");
        }
        if (screenId < 0 || screenId >= devices.length) {
            throw new DesktopEnvironmentException(MaterialReasons.CONTENT_INVALID,
                    "screenId 越界: " + screenId + ", 可用屏幕数 " + devices.length);
        }
        return devices[screenId];
    }

    /**
     * Build the machine identifier from host name and operating system.
     *
     * @return identifier such as {@code host@Windows 11}
     */
    private static String machineId() {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException ex) {
            host = "unknown-host";
        }
        return host + "@" + System.getProperty("os.name", "unknown-os");
    }
}
