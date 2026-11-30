/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.tools;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;
import com.openjiuwen.agents.multimodal.ObservationToolServices;
import com.openjiuwen.agents.multimodal.preprocess.ClarityPreset;
import com.openjiuwen.agents.multimodal.preprocess.EncodeOptions;
import com.openjiuwen.agents.multimodal.preprocess.ResizeMode;
import com.openjiuwen.agents.multimodal.preprocess.TransformOp;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;

/**
 * Tool {@code image_resize}: proportional resize towards exactly one target.
 *
 * <p>Targets {@code width}, {@code height}, {@code longest_edge}, {@code scale}
 * and {@code clarity} are mutually exclusive. The clarity preset caps the longest
 * edge and applies a preset quality without ever enlarging, because scaling cannot
 * recover detail the original does not contain.</p>
 *
 * @since 0.1.3
 */
public class ImageResizeTool extends Tool {
    private static final String TOOL_NAME = "image_resize";
    private static final double MAX_SCALE = 10.0;

    private final ObservationToolServices services;

    /**
     * Create the tool with the default card id.
     *
     * @param services shared service bundle
     */
    public ImageResizeTool(ObservationToolServices services) {
        this(TOOL_NAME, services);
    }

    /**
     * Create the tool with an explicit card id.
     *
     * @param cardId   card identifier used by the tool registry
     * @param services shared service bundle
     */
    public ImageResizeTool(String cardId, ObservationToolServices services) {
        super(buildCard(cardId));
        this.services = services;
    }

    /**
     * Parsed resize target with its encode preferences.
     *
     * @param op     resize operation
     * @param encode encode preferences, preset quality for clarity targets
     */
    private record ParsedTarget(TransformOp.Resize op, EncodeOptions encode) {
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
        properties.put("width", ImageToolSupport.typedProperty("integer", "目标宽度（像素），高度等比；与其他目标互斥"));
        properties.put("height", ImageToolSupport.typedProperty("integer", "目标高度（像素），宽度等比；与其他目标互斥"));
        properties.put("longest_edge", ImageToolSupport.typedProperty("integer", "目标最长边（像素），等比缩放"));
        properties.put("scale", ImageToolSupport.typedProperty("number", "缩放因子，取值 (0, 10]"));
        properties.put("clarity", ImageToolSupport.typedProperty("string", "清晰度预设 default/low/high：封顶最长边并套用预设质量，只缩不放"));
        properties.put("description", ImageToolSupport.typedProperty("string", "可选，本次缩放的用途说明"));

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("source"));

        return ToolCard.builder().id(cardId).name(TOOL_NAME)
                .description("等比缩放图片。width/height/longest_edge/scale/clarity 必须且只能提供一个；"
                        + "支持本地路径、http(s) URL、data URL 与 asset:<assetId> 引用；" + "派生图从不可变原图一次编码合成，相同参数命中缓存。")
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
            ParsedTarget target = parseTarget(inputs);
            ImageToolSupport.ToolCallContext context = new ImageToolSupport.ToolCallContext(source, description,
                    Map.of());
            return ImageToolSupport.pipeline(services, context, source, target.op(), target.encode());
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
     * Parse the mutually exclusive resize targets.
     *
     * @param inputs tool inputs
     * @return parsed operation with encode preferences
     * @throws ImageMaterialException with {@code CONTENT_INVALID} when not exactly one target is given
     */
    private ParsedTarget parseTarget(Map<String, Object> inputs) throws ImageMaterialException {
        OptionalInt width = positiveInteger(inputs, "width");
        OptionalInt height = positiveInteger(inputs, "height");
        OptionalInt longestEdge = positiveInteger(inputs, "longest_edge");
        OptionalDouble scale = ImageToolSupport.optionalDouble(inputs, "scale");
        Optional<String> clarity = ImageToolSupport.optionalText(inputs, "clarity");
        int provided = countProvided(width.isPresent(), height.isPresent(), longestEdge.isPresent(), scale.isPresent(),
                clarity.isPresent());
        if (provided != 1) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate",
                    "width/height/longest_edge/scale/clarity 必须且只能提供一个, 当前提供 " + provided + " 个");
        }
        if (clarity.isPresent()) {
            ClarityPreset preset = ClarityPreset.parse(clarity.get());
            TransformOp.Resize op = new TransformOp.Resize(ResizeMode.LONGEST_EDGE, preset.maxSide(), true);
            return new ParsedTarget(op, EncodeOptions.auto(preset.quality()));
        }
        EncodeOptions encode = EncodeOptions.auto(services.config().jpegQuality());
        if (width.isPresent()) {
            return new ParsedTarget(new TransformOp.Resize(ResizeMode.WIDTH, width.getAsInt(), false), encode);
        }
        if (height.isPresent()) {
            return new ParsedTarget(new TransformOp.Resize(ResizeMode.HEIGHT, height.getAsInt(), false), encode);
        }
        if (longestEdge.isPresent()) {
            return new ParsedTarget(new TransformOp.Resize(ResizeMode.LONGEST_EDGE, longestEdge.getAsInt(), false),
                    encode);
        }
        double factor = scale.getAsDouble();
        if (factor <= 0 || factor > MAX_SCALE) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate",
                    "scale 必须在 (0, 10] 内, 实际: " + factor);
        }
        return new ParsedTarget(new TransformOp.Resize(ResizeMode.SCALE, factor, false), encode);
    }

    /**
     * Read an optional positive integer target.
     *
     * @param inputs tool inputs
     * @param key    parameter name
     * @return the value, or empty when absent
     * @throws ImageMaterialException with {@code CONTENT_INVALID} when not positive
     */
    private static OptionalInt positiveInteger(Map<String, Object> inputs, String key) throws ImageMaterialException {
        OptionalInt value = ImageToolSupport.optionalInteger(inputs, key);
        if (value.isPresent() && value.getAsInt() <= 0) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate", key + " 必须为正整数");
        }
        return value;
    }

    /**
     * Count how many candidate targets were provided.
     *
     * @param isProvided one flag per candidate target
     * @return number of provided candidates
     */
    private static int countProvided(boolean... isProvided) {
        int count = 0;
        for (boolean isPresent : isProvided) {
            if (isPresent) {
                count++;
            }
        }
        return count;
    }
}
