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

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tool {@code image_crop}: cut one pixel region out of an image.
 *
 * <p>The region is interpreted in the current image pixel space with a top-left
 * origin. Out-of-bounds regions fail explicitly instead of being silently
 * truncated. The derived image is recomposed from the immutable original with a
 * single encode pass.</p>
 *
 * <p>When the cropped longest side is below {@code min_side} the region is
 * enlarged to that floor so the model can actually resolve it. Enlarging is
 * interpolation and is reported as such; it never recovers detail the original
 * does not contain.</p>
 *
 * @since 0.1.3
 */
public class ImageCropTool extends Tool {
    private static final String TOOL_NAME = "image_crop";

    private final ObservationToolServices services;

    /**
     * Create the tool with the default card id.
     *
     * @param services shared service bundle
     */
    public ImageCropTool(ObservationToolServices services) {
        this(TOOL_NAME, services);
    }

    /**
     * Create the tool with an explicit card id.
     *
     * @param cardId   card identifier used by the tool registry
     * @param services shared service bundle
     */
    public ImageCropTool(String cardId, ObservationToolServices services) {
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
        Map<String, Object> regionProps = new LinkedHashMap<>();
        regionProps.put("x", ImageToolSupport.typedProperty("integer", "左偏移（像素，非负）"));
        regionProps.put("y", ImageToolSupport.typedProperty("integer", "上偏移（像素，非负）"));
        regionProps.put("width", ImageToolSupport.typedProperty("integer", "区域宽度（像素，正数）"));
        regionProps.put("height", ImageToolSupport.typedProperty("integer", "区域高度（像素，正数）"));
        Map<String, Object> region = ImageToolSupport.typedProperty("object", "裁剪区域，当前图像像素坐标，左上原点；越界显式失败，不做静默截断");
        region.put("properties", regionProps);
        region.put("required", List.of("x", "y", "width", "height"));
        properties.put("region", region);
        properties.put("description", ImageToolSupport.typedProperty("string", "可选，本次裁剪的用途说明"));
        properties.put("min_side", ImageToolSupport.typedProperty("integer",
                "可选，裁剪后最长边不足该值时等比放大到该值（插值放大，不恢复原图没有的细节），默认 " + ImageToolSupport.DEFAULT_MIN_SIDE + "；传 0 关闭放大"));

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("source", "region"));

        return ToolCard.builder().id(cardId).name(TOOL_NAME)
                .description("裁剪图片指定区域。支持本地路径、http(s) URL、data URL 与 asset:<assetId> 引用；"
                        + "返回派生图片、坐标映射与资产标识，相同原图版本与相同参数命中缓存，不发生二次有损压缩。" + "裁剪后最长边不足 min_side（默认 "
                        + ImageToolSupport.DEFAULT_MIN_SIDE
                        + "）时等比放大到 min_side，结果以 interpolated/effectiveScale 如实标注为插值放大。")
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
            TransformOp.Crop crop = ImageToolSupport.parseRegion(inputs.get("region"));
            int minSide = ImageToolSupport.minSideOr(inputs, "min_side", ImageToolSupport.DEFAULT_MIN_SIDE);
            int croppedLongestSide = Math.max(crop.width(), crop.height());
            List<TransformOp> ops = new ArrayList<>(2);
            ops.add(crop);
            boolean isInterpolated = ImageToolSupport.appendMinSideFloor(ops, croppedLongestSide, minSide);
            EncodeOptions encode = EncodeOptions.auto(services.config().jpegQuality());
            ImageToolSupport.ToolCallContext context = new ImageToolSupport.ToolCallContext(source, description,
                    ImageToolSupport.upscaleFacts(croppedLongestSide, minSide, isInterpolated));
            return ImageToolSupport.pipeline(services, context, source, ops, encode);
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
