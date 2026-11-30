/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.tools;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;
import com.openjiuwen.agents.multimodal.ObservationToolServices;
import com.openjiuwen.agents.multimodal.desktop.DesktopConnector;
import com.openjiuwen.agents.multimodal.desktop.DesktopEnvironmentException;
import com.openjiuwen.agents.multimodal.desktop.DesktopScreenshotResult;
import com.openjiuwen.agents.multimodal.material.ResolvedImage;
import com.openjiuwen.agents.multimodal.preprocess.ImageEncoder;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.harness.tools.ToolOutput;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tool {@code desktop_screenshot}: capture the desktop of one connection.
 *
 * <p>Capture and returned metadata come from the injected {@link DesktopConnector};
 * operations on one connection run serially. The capture is stored as an original
 * image asset, so follow-up tools can reference it via {@code asset:<id>}. A
 * missing desktop session fails explicitly instead of returning a placeholder.</p>
 *
 * @since 0.1.3
 */
public class DesktopScreenshotTool extends Tool {
    private static final String TOOL_NAME = "desktop_screenshot";
    private static final String DEFAULT_CONNECTION_ID = "local";

    private final ObservationToolServices services;
    private final DesktopConnector connector;
    private final Map<String, Object> connectionLocks = new ConcurrentHashMap<>();

    /**
     * Create the tool.
     *
     * @param services  shared service bundle for asset storage
     * @param connector desktop backend
     */
    public DesktopScreenshotTool(ObservationToolServices services, DesktopConnector connector) {
        super(buildCard());
        this.services = services;
        this.connector = connector;
    }

    /**
     * Build the tool card and input schema.
     *
     * @return the tool card
     */
    private static ToolCard buildCard() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("connectionId", ImageToolSupport.typedProperty("string", "桌面连接标识，缺省 local"));
        properties.put("screenId", ImageToolSupport.typedProperty("integer", "屏幕序号（多屏时指定），缺省 0"));

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of());

        return ToolCard.builder().id(TOOL_NAME).name(TOOL_NAME)
                .description("截取目标机器桌面屏幕。返回截图、机器标识、屏幕序号与采集时间；截图保存为图片资产，"
                        + "可用 asset:<assetId> 交给裁剪/旋转/缩放工具继续处理。同一连接上的操作串行执行；" + "无桌面会话或后端不可用时显式失败，不返回占位成功。")
                .inputParams(schema).build();
    }

    /**
     * Execute one tool call.
     *
     * @param inputs model provided parameters
     * @param kwargs additional invocation arguments
     * @return the tool output, never a placeholder success
     */
    @Override
    public Object invoke(Map<String, Object> inputs, Map<String, Object> kwargs) {
        String resolvedConnectionId = ImageToolSupport.optionalText(inputs, "connectionId")
                .orElse(DEFAULT_CONNECTION_ID);
        try {
            int screenId = ImageToolSupport.optionalInt(inputs, "screenId", 0);
            if (screenId < 0) {
                throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate", "screenId 不能为负");
            }
            DesktopScreenshotResult result = captureSerially(resolvedConnectionId, screenId);
            ResolvedImage image = services.materialService().ingest(result.pngBytes());
            return successPayload(resolvedConnectionId, result, image);
        } catch (DesktopEnvironmentException ex) {
            return ImageToolSupport.failure(ex.getReason(), "capture", ex.getMessage());
        } catch (ImageMaterialException ex) {
            return ImageToolSupport.failure(ex);
        }
    }

    /**
     * Stream the complete result as a single item.
     *
     * @param inputs model provided parameters
     * @param kwargs additional invocation arguments
     * @return iterator with exactly one tool output
     */
    @Override
    public Iterator<Object> stream(Map<String, Object> inputs, Map<String, Object> kwargs) {
        return List.of(invoke(inputs, kwargs)).iterator();
    }

    /**
     * Run the capture while holding the per-connection lock.
     *
     * @param connectionId connection identity
     * @param screenId     zero based screen index
     * @return the real capture result
     * @throws DesktopEnvironmentException when the backend cannot capture
     */
    private DesktopScreenshotResult captureSerially(String connectionId, int screenId)
            throws DesktopEnvironmentException {
        Object lock = connectionLocks.computeIfAbsent(connectionId, key -> new Object());
        synchronized (lock) {
            return connector.screenshot(connectionId, screenId);
        }
    }

    /**
     * Build the success payload on the multimodal compatibility channel.
     *
     * @param connectionId resolved connection identity
     * @param result       capture result with provenance
     * @param image        stored original asset of the capture
     * @return successful tool output
     */
    private ToolOutput successPayload(String connectionId, DesktopScreenshotResult result, ResolvedImage image) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "image");
        item.put("source_path", "desktop://" + connectionId + "/screen/" + result.screenId());
        item.put("label", TOOL_NAME);
        item.put("data_url", ImageEncoder.dataUrl("png", result.pngBytes()));

        Map<String, Object> screen = new LinkedHashMap<>();
        screen.put("screenId", result.screenId());
        screen.put("width", result.width());
        screen.put("height", result.height());

        Map<String, Object> assetInfo = new LinkedHashMap<>();
        assetInfo.put("assetId", image.assetId());
        assetInfo.put("version", image.version());

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("multimodal", List.of(item));
        data.put("count", 1);
        data.put("connectionId", connectionId);
        data.put("machineId", result.machineId());
        data.put("capturedAt", OffsetDateTime.ofInstant(result.capturedAt(), ZoneId.systemDefault()).toString());
        data.put("screen", screen);
        data.put("asset", assetInfo);
        data.put("backend", connector.describeBackend());
        return new ToolOutput(true, data, null);
    }
}
