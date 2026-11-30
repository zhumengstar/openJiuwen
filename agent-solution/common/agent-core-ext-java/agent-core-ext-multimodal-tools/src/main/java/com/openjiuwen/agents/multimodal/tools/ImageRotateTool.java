/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.tools;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.ObservationToolServices;
import com.openjiuwen.agents.multimodal.preprocess.EncodeOptions;
import com.openjiuwen.agents.multimodal.preprocess.TransformOp;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tool {@code image_rotate}: clockwise rotation with an expanding canvas.
 *
 * @since 0.1.3
 */
public class ImageRotateTool extends Tool {
    private static final String TOOL_NAME = "image_rotate";

    private final ObservationToolServices services;

    /**
     * Create the tool with the default card id.
     *
     * @param services shared service bundle
     */
    public ImageRotateTool(ObservationToolServices services) {
        this(TOOL_NAME, services);
    }

    /**
     * Create the tool with an explicit card id.
     *
     * @param cardId   card identifier used by the tool registry
     * @param services shared service bundle
     */
    public ImageRotateTool(String cardId, ObservationToolServices services) {
        super(buildCard(cardId));
        this.services = services;
    }

    /**
     * Build the tool card and input schema.
     *
     * @param cardId card identifier
     * @return the tool card
     */
    private static ToolCard buildCard(String cardId) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("source", ImageToolSupport.sourceProperty());
        properties.put("angle",
                ImageToolSupport.typedProperty("integer", "顺时针旋转角度（度），负值按逆时针归一化到 [0,360)，缺省 0；画布自动外接扩展"));
        properties.put("description", ImageToolSupport.typedProperty("string", "可选，本次旋转的用途说明"));

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("source"));

        return ToolCard.builder().id(cardId).name(TOOL_NAME).description(
                "按顺时针角度旋转图片，画布外接扩展不裁掉内容。支持本地路径、http(s) URL、" + "data URL 与 asset:<assetId> 引用；派生图始终从不可变原图一次编码合成。")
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
        try {
            String source = ImageToolSupport.requiredSource(inputs);
            String description = ImageToolSupport.optionalText(inputs, "description").orElse(TOOL_NAME);
            int angle = ImageToolSupport.optionalInt(inputs, "angle", 0);
            TransformOp.Rotate rotate = new TransformOp.Rotate(angle);
            EncodeOptions encode = EncodeOptions.auto(services.config().jpegQuality());
            ImageToolSupport.ToolCallContext context = new ImageToolSupport.ToolCallContext(source, description,
                    Map.of());
            return ImageToolSupport.pipeline(services, context, source, rotate, encode);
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
}
