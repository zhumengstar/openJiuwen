/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.tools;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;
import com.openjiuwen.agents.multimodal.ObservationToolServices;
import com.openjiuwen.agents.multimodal.material.ImageAsset;
import com.openjiuwen.agents.multimodal.material.ImageMaterialService;
import com.openjiuwen.agents.multimodal.material.MaterialRef;
import com.openjiuwen.agents.multimodal.preprocess.ClarityPreset;
import com.openjiuwen.agents.multimodal.preprocess.EncodeOptions;
import com.openjiuwen.agents.multimodal.preprocess.ImageEncoder;
import com.openjiuwen.agents.multimodal.preprocess.ProcessedImage;
import com.openjiuwen.agents.multimodal.preprocess.ResizeMode;
import com.openjiuwen.agents.multimodal.preprocess.TransformChain;
import com.openjiuwen.agents.multimodal.preprocess.TransformOp;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalInt;

/**
 * Shared execution pipeline and parameter helpers of the image tools.
 *
 * <p>{@link #runChain} resolves the source, appends operations to the existing
 * chain, validates crop geometry against the current image, serves cache hits and
 * otherwise recomposes from the immutable original with a single encode pass. The
 * {@link #pipeline} overloads and the batch observation tool share this path.</p>
 *
 * @since 0.1.3
 */
public final class ImageToolSupport {
    /** Default minimum longest side, in pixels, applied after a crop so small regions stay legible. */
    public static final int DEFAULT_MIN_SIDE = 512;

    private static final int ASSET_ID_BODY_LENGTH = 16;

    /** Clarity preset used when composing page images for direct model calls. */
    private static final ClarityPreset CONTENT_CLARITY = ClarityPreset.DEFAULT;

    /**
     * Static shared pipeline and parameter helpers; instantiation is not meaningful.
     */
    private ImageToolSupport() {
    }

    /**
     * Echo values identifying one tool call in the result payload.
     *
     * @param sourceEcho source string as provided by the model
     * @param label      description when provided, otherwise the tool name
     * @param extraFacts additional top level facts merged into the payload, may be empty
     */
    public record ToolCallContext(String sourceEcho, String label, Map<String, Object> extraFacts) {
    }

    /**
     * Outcome of one composed chain execution.
     *
     * @param ref        resolved material the chain was composed from
     * @param asset      derived asset, cached or freshly processed
     * @param isCacheHit whether the asset came from the cache
     */
    public record ChainOutcome(MaterialRef ref, ImageAsset asset, boolean isCacheHit) {
    }

    /**
     * Compose and run a chain of operations on one source.
     *
     * @param services shared services
     * @param source   source string as provided by the model
     * @param ops      operations to append, in application order
     * @param encode   encode preferences
     * @return the chain outcome
     * @throws ImageMaterialException with a structured reason when any step fails
     */
    public static ChainOutcome runChain(ObservationToolServices services, String source, List<TransformOp> ops,
            EncodeOptions encode) throws ImageMaterialException {
        MaterialRef ref = services.materialService().resolve(source);
        TransformChain chain = ref.chain();
        for (TransformOp op : ops) {
            validateCropBounds(op, ref);
            chain = chain.append(op);
        }
        String cacheKey = services.store().cacheKey(ref.original().version(), chain.canonicalKey(), encode.key());
        ImageAsset cached = services.store().findCached(cacheKey);
        if (cached != null) {
            return new ChainOutcome(ref, cached, true);
        }
        ProcessedImage processed = services.preprocessor().process(ref.original(), chain, encode);
        ImageAsset asset = toAsset(processed, ref, chain, encode);
        services.store().putDerived(cacheKey, asset);
        return new ChainOutcome(ref, asset, false);
    }

    /**
     * 解析并校验纯字符串图片来源列表参数（兼容单个字符串），供直接调模型的工具共用。
     *
     * @param raw       images 参数原值
     * @param maxImages 单次调用上限
     * @return 去空白后的非空来源列表
     * @throws ImageMaterialException 类型不符或为空时为 {@code CONTENT_INVALID}，
     *         超过上限时为 {@code CONTENT_LIMIT_EXCEEDED}
     */
    public static List<String> parseImageSources(Object raw, int maxImages) throws ImageMaterialException {
        List<?> items;
        if (raw instanceof List<?> list) {
            items = list;
        } else if (raw instanceof String single) {
            items = List.of(single);
        } else {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate", "images 必须是图片来源字符串数组");
        }
        List<String> images = new ArrayList<>(items.size());
        for (Object item : items) {
            if (!(item instanceof String source)) {
                throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate",
                        "images 每项必须是图片来源字符串, 实际: " + item);
            }
            if (!source.isBlank()) {
                images.add(source.trim());
            }
        }
        if (images.isEmpty()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate", "images 不能为空，必须是图片来源数组");
        }
        if (images.size() > maxImages) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_LIMIT_EXCEEDED, "validate",
                    "images 超过单次上限 " + maxImages + " 张（实际 " + images.size() + "）");
        }
        return images;
    }

    /**
     * 组装图文 content 块：文本在前、页面图随后（image_url + data URL），供直接调模型的工具共用。
     *
     * <p>图片走共享预处理链：派生资产按其当前链（裁剪/旋转/缩放）出图，EXIF 方向归一，
     * 最长边按默认清晰度封顶（只缩不放），与 image_observe 默认行为一致。</p>
     *
     * @param services 共享服务
     * @param text     置于图片之前的文本指令
     * @param images   图片来源列表
     * @return 按顺序排列的 text 与 image_url 内容块
     * @throws ImageMaterialException 任一图片解析或预处理失败时，携带结构化原因
     */
    public static List<Map<String, Object>> textAndImageContent(ObservationToolServices services, String text,
            List<String> images) throws ImageMaterialException {
        List<Map<String, Object>> blocks = new ArrayList<>();
        Map<String, Object> textBlock = new LinkedHashMap<>();
        textBlock.put("type", "text");
        textBlock.put("text", text);
        blocks.add(textBlock);
        List<TransformOp> cap = List
                .of(new TransformOp.Resize(ResizeMode.LONGEST_EDGE, CONTENT_CLARITY.maxSide(), true));
        EncodeOptions encode = EncodeOptions.auto(CONTENT_CLARITY.quality());
        for (String source : images) {
            ImageAsset asset = runChain(services, source, cap, encode).asset();
            String dataUrl = ImageEncoder.dataUrl(asset.format(), asset.encodedBytes());
            Map<String, Object> imageUrl = new LinkedHashMap<>();
            imageUrl.put("url", dataUrl);
            Map<String, Object> image = new LinkedHashMap<>();
            image.put("type", "image_url");
            image.put("image_url", imageUrl);
            blocks.add(image);
        }
        return blocks;
    }

    /**
     * Run the shared pipeline for one appended operation.
     *
     * @param services shared services
     * @param context  call echo values and extra facts
     * @param source   source string as provided by the model
     * @param op       operation to append to the resolved chain
     * @param encode   encode preferences
     * @return success payload with the derived image, or a structured failure
     */
    public static ToolOutput pipeline(ObservationToolServices services, ToolCallContext context, String source,
            TransformOp op, EncodeOptions encode) {
        return pipeline(services, context, source, List.of(op), encode);
    }

    /**
     * Run the shared pipeline for a composed operation chain.
     *
     * @param services shared services
     * @param context  call echo values and extra facts merged into the payload
     * @param source   source string as provided by the model
     * @param ops      operations to append, in application order
     * @param encode   encode preferences
     * @return success payload with the derived image, or a structured failure
     */
    public static ToolOutput pipeline(ObservationToolServices services, ToolCallContext context, String source,
            List<TransformOp> ops, EncodeOptions encode) {
        try {
            ChainOutcome outcome = runChain(services, source, ops, encode);
            return success(context, outcome);
        } catch (ImageMaterialException ex) {
            return failure(ex);
        }
    }

    /**
     * Read the minimum longest side floor parameter.
     *
     * @param inputs       tool inputs
     * @param key          parameter name
     * @param defaultValue floor used when the parameter is absent
     * @return the effective floor in pixels, zero when disabled
     * @throws ImageMaterialException with {@code CONTENT_INVALID} on a negative value
     */
    public static int minSideOr(Map<String, Object> inputs, String key, int defaultValue)
            throws ImageMaterialException {
        int value = optionalInt(inputs, key, defaultValue);
        if (value < 0) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate", key + " 不能为负");
        }
        return value;
    }

    /**
     * Append an upscale floor operation when the current longest side is below it.
     *
     * <p>Enlarging is interpolation only: it makes a small region legible to the model,
     * it never recovers detail the original does not contain.</p>
     *
     * @param ops         operations to append to, mutated in place
     * @param longestSide longest side produced by the preceding operations, zero when unknown
     * @param minSide     floor in pixels, zero or negative disables the floor
     * @return true when a floor resize was appended
     */
    public static boolean appendMinSideFloor(List<TransformOp> ops, int longestSide, int minSide) {
        if (minSide <= 0 || longestSide <= 0 || longestSide >= minSide) {
            return false;
        }
        ops.add(new TransformOp.Resize(ResizeMode.LONGEST_EDGE, minSide, false));
        return true;
    }

    /**
     * Build the facts describing one minimum side floor application.
     *
     * @param croppedLongestSide longest side of the cropped region in pixels
     * @param minSide            effective floor in pixels, zero when disabled
     * @param isInterpolated     whether the floor enlarged the crop
     * @return floor facts, carrying the effective scale only when interpolation happened
     */
    public static Map<String, Object> upscaleFacts(int croppedLongestSide, int minSide, boolean isInterpolated) {
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("croppedLongestSide", croppedLongestSide);
        facts.put("minSide", minSide);
        facts.put("interpolated", isInterpolated);
        if (isInterpolated) {
            facts.put("effectiveScale", minSide / (double) croppedLongestSide);
        }
        return facts;
    }

    /**
     * Validate a crop operation against the current image geometry.
     *
     * @param op  operation about to run
     * @param ref resolved material with current dimensions
     * @throws ImageMaterialException with {@code CONTENT_INVALID} when the region leaves the image
     */
    private static void validateCropBounds(TransformOp op, MaterialRef ref) throws ImageMaterialException {
        if (!(op instanceof TransformOp.Crop crop)) {
            return;
        }
        boolean isOutOfBounds = crop.x() + crop.width() > ref.currentWidth()
                || crop.y() + crop.height() > ref.currentHeight();
        if (isOutOfBounds) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate",
                    "裁剪区域越界: region=(" + crop.x() + "," + crop.y() + "," + crop.width() + "," + crop.height() + ") 图像=("
                            + ref.currentWidth() + "x" + ref.currentHeight() + "), 不做静默截断");
        }
    }

    /**
     * Convert a processing outcome into a storable derived asset.
     *
     * @param processed single-encode outcome
     * @param ref       resolved material
     * @param chain     full chain composed from the original
     * @param encode    encode preferences
     * @return derived asset entry
     */
    private static ImageAsset toAsset(ProcessedImage processed, MaterialRef ref, TransformChain chain,
            EncodeOptions encode) {
        String version = ImageMaterialService.sha256Hex(processed.bytes());
        String assetId = "img-" + version.substring(0, ASSET_ID_BODY_LENGTH);
        return new ImageAsset(assetId, version, processed.format(), processed.width(), processed.height(),
                ref.original().assetId(), chain, encode.key(), processed.bytes());
    }

    /**
     * Build the success payload on the multimodal compatibility channel.
     *
     * @param context call echo values and extra facts
     * @param outcome chain outcome
     * @return successful tool output
     */
    private static ToolOutput success(ToolCallContext context, ChainOutcome outcome) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("multimodal", List.of(multimodalItem(context.sourceEcho(), context.label(), outcome.asset())));
        data.put("count", 1);
        data.put("asset", assetInfo(outcome.ref(), outcome.asset(), outcome.isCacheHit()));
        data.put("transform", transformInfo(outcome.ref(), outcome.asset()));
        data.putAll(context.extraFacts());
        return new ToolOutput(true, data, null);
    }

    /**
     * Build one multimodal compatibility channel image item.
     *
     * @param sourceEcho source string as provided by the model
     * @param label      human readable label
     * @param asset      derived asset carrying the encoded bytes
     * @return item map consumable by the agent tool result channel
     */
    public static Map<String, Object> multimodalItem(String sourceEcho, String label, ImageAsset asset) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "image");
        item.put("source_path", sourceEcho);
        item.put("label", label);
        item.put("data_url", ImageEncoder.dataUrl(asset.format(), asset.encodedBytes()));
        return item;
    }

    /**
     * Build the asset fact block of a derived image.
     *
     * @param ref        resolved material
     * @param asset      derived asset
     * @param isCacheHit whether the asset came from the cache
     * @return asset facts with origin version linkage
     */
    public static Map<String, Object> assetInfo(MaterialRef ref, ImageAsset asset, boolean isCacheHit) {
        Map<String, Object> assetInfo = new LinkedHashMap<>();
        assetInfo.put("assetId", asset.assetId());
        assetInfo.put("version", asset.version());
        assetInfo.put("format", asset.format());
        assetInfo.put("width", asset.width());
        assetInfo.put("height", asset.height());
        assetInfo.put("derivedFrom", ref.original().assetId());
        assetInfo.put("originalVersion", ref.original().version());
        assetInfo.put("cacheHit", isCacheHit);
        return assetInfo;
    }

    /**
     * Build the transform fact block including coordinate scales to the original.
     *
     * @param ref   resolved material
     * @param asset derived asset
     * @return transform facts with the canonical operation chain
     */
    public static Map<String, Object> transformInfo(MaterialRef ref, ImageAsset asset) {
        Map<String, Object> transform = new LinkedHashMap<>();
        transform.put("chain", asset.chain().ops().stream().map(TransformOp::key).toList());
        transform.put("scaleX", asset.width() / (double) ref.original().width());
        transform.put("scaleY", asset.height() / (double) ref.original().height());
        return transform;
    }

    /**
     * Build a failure payload from a material exception.
     *
     * @param ex structured failure
     * @return failed tool output carrying reason and stage
     */
    public static ToolOutput failure(ImageMaterialException ex) {
        return failure(ex.getReason(), ex.getStage(), ex.getMessage());
    }

    /**
     * Build a failure payload from explicit fields.
     *
     * @param reason  structured reason from {@link MaterialReasons}
     * @param stage   pipeline stage
     * @param message human readable message
     * @return failed tool output carrying reason and stage
     */
    public static ToolOutput failure(String reason, String stage, String message) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("reason", reason);
        data.put("stage", stage);
        data.put("message", message);
        return new ToolOutput(false, data, reason + "(stage=" + stage + "): " + message);
    }

    /**
     * Parse and validate a region parameter into a crop operation.
     *
     * @param raw region parameter value
     * @return the crop operation
     * @throws ImageMaterialException with {@code CONTENT_INVALID} when the region is malformed
     */
    public static TransformOp.Crop parseRegion(Object raw) throws ImageMaterialException {
        if (!(raw instanceof Map<?, ?> region)) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate",
                    "region 必须是 {x,y,width,height} 对象");
        }
        int x = intField(region, "x");
        int y = intField(region, "y");
        int width = intField(region, "width");
        int height = intField(region, "height");
        if (x < 0 || y < 0) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate", "region 原点不能为负");
        }
        if (width <= 0 || height <= 0) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate", "region 宽高必须为正数");
        }
        return new TransformOp.Crop(x, y, width, height);
    }

    /**
     * Read one mandatory integer field of a region object.
     *
     * @param region region map
     * @param key    field name
     * @return the field value
     * @throws ImageMaterialException with {@code CONTENT_INVALID} when missing or not an integer
     */
    private static int intField(Map<?, ?> region, String key) throws ImageMaterialException {
        Object value = region.get(key);
        if (value == null) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate", "region 缺少字段 " + key);
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException ex) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate",
                    "region." + key + " 必须是整数, 实际: " + value);
        }
    }

    /**
     * Read the mandatory source parameter.
     *
     * @param inputs tool inputs
     * @return trimmed non-empty source string
     * @throws ImageMaterialException with {@code CONTENT_INVALID} when absent or blank
     */
    public static String requiredSource(Map<String, Object> inputs) throws ImageMaterialException {
        Optional<String> source = optionalText(inputs, "source");
        if (source.isEmpty()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate", "source 不能为空");
        }
        return source.get();
    }

    /**
     * Read an optional trimmed text parameter.
     *
     * @param inputs tool inputs
     * @param key    parameter name
     * @return the trimmed text, or empty when absent or blank
     */
    public static Optional<String> optionalText(Map<String, Object> inputs, String key) {
        Object value = inputs == null ? null : inputs.get(key);
        if (value == null) {
            return Optional.empty();
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? Optional.empty() : Optional.of(text);
    }

    /**
     * Read an optional integer parameter with a default.
     *
     * @param inputs       tool inputs
     * @param key          parameter name
     * @param defaultValue value used when the parameter is absent
     * @return the parsed integer
     * @throws ImageMaterialException with {@code CONTENT_INVALID} when the value is not an integer
     */
    public static int optionalInt(Map<String, Object> inputs, String key, int defaultValue)
            throws ImageMaterialException {
        return optionalInteger(inputs, key).orElse(defaultValue);
    }

    /**
     * Read an optional integer parameter without a default.
     *
     * @param inputs tool inputs
     * @param key    parameter name
     * @return the parsed integer, or empty when absent or blank
     * @throws ImageMaterialException with {@code CONTENT_INVALID} when the value is not an integer
     */
    public static OptionalInt optionalInteger(Map<String, Object> inputs, String key) throws ImageMaterialException {
        Optional<String> text = optionalText(inputs, key);
        if (text.isEmpty()) {
            return OptionalInt.empty();
        }
        try {
            return OptionalInt.of(Integer.parseInt(text.get()));
        } catch (NumberFormatException ex) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate",
                    key + " 必须是整数, 实际: " + text.get());
        }
    }

    /**
     * Read an optional floating point parameter.
     *
     * @param inputs tool inputs
     * @param key    parameter name
     * @return the parsed value, or empty when absent or blank
     * @throws ImageMaterialException with {@code CONTENT_INVALID} when the value is not a number
     */
    public static OptionalDouble optionalDouble(Map<String, Object> inputs, String key) throws ImageMaterialException {
        Optional<String> text = optionalText(inputs, key);
        if (text.isEmpty()) {
            return OptionalDouble.empty();
        }
        try {
            return OptionalDouble.of(Double.parseDouble(text.get()));
        } catch (NumberFormatException ex) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate",
                    key + " 必须是数字, 实际: " + text.get());
        }
    }

    /**
     * Copy a wildcard keyed map into a string keyed map without an unchecked cast.
     *
     * @param source map whose keys are stringified
     * @return a new insertion ordered map with string keys
     */
    public static Map<String, Object> stringKeyedMap(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>(source.size());
        source.forEach((key, value) -> copy.put(String.valueOf(key), value));
        return copy;
    }

    /**
     * Build the source property shared by all image tool schemas.
     *
     * @return mutable schema fragment
     */
    public static Map<String, Object> sourceProperty() {
        return typedProperty("string", "图片来源: 本地路径、http(s) URL、data URL 或 asset:<assetId> 引用");
    }

    /**
     * Build a typed schema property with a description.
     *
     * @param type        JSON schema type name
     * @param description parameter description shown to the model
     * @return mutable schema fragment
     */
    public static Map<String, Object> typedProperty(String type, String description) {
        Map<String, Object> property = new LinkedHashMap<>();
        property.put("type", type);
        property.put("description", description);
        return property;
    }
}
