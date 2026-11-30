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
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tool {@code image_observe}: batch observation entry of the multimodal feature.
 *
 * <p>Accepts an ordered list of images, each with a mandatory source and optional
 * description, region, rotation and clarity. Every item runs the shared
 * preprocessing chain (crop, rotate, clarity capped resize, single encode) under
 * controlled parallelism; completion order never changes the output order. A
 * failed item does not cancel the others; the batch fails only when every item
 * failed. The batch cap is explicit and never auto-split.</p>
 *
 * @since 0.1.3
 */
public class ImageObserveTool extends Tool {
    private static final String TOOL_NAME = "image_observe";
    private static final int MAX_IMAGES_PER_CALL = 20;
    private static final int PARALLELISM = 4;
    private static final String THREAD_NAME_PREFIX = "image-observe";

    private final ObservationToolServices services;

    /**
     * Create the tool with the default card id.
     *
     * @param services shared service bundle
     */
    public ImageObserveTool(ObservationToolServices services) {
        this(TOOL_NAME, services);
    }

    /**
     * Create the tool with an explicit card id.
     *
     * @param cardId   card identifier used by the tool registry
     * @param services shared service bundle
     */
    public ImageObserveTool(String cardId, ObservationToolServices services) {
        super(buildCard(cardId));
        this.services = services;
    }

    /**
     * One item result paired with its multimodal channel entry when successful.
     *
     * @param item           ordered item fact block with index and status
     * @param multimodalItem image entry for the compatibility channel, null when not successful
     */
    private record ItemOutcome(Map<String, Object> item, Map<String, Object> multimodalItem) {
    }

    /**
     * Build the tool card and input schema.
     *
     * @param cardId card identifier
     * @return the tool card
     */
    private static ToolCard buildCard(String cardId) {
        Map<String, Object> itemProps = new LinkedHashMap<>();
        itemProps.put("source", ImageToolSupport.sourceProperty());
        itemProps.put("description", ImageToolSupport.typedProperty("string", "可选，本张图片的说明，随结果按原顺序返回"));
        Map<String, Object> regionProps = new LinkedHashMap<>();
        regionProps.put("x", ImageToolSupport.typedProperty("integer", "左偏移（像素，非负）"));
        regionProps.put("y", ImageToolSupport.typedProperty("integer", "上偏移（像素，非负）"));
        regionProps.put("width", ImageToolSupport.typedProperty("integer", "区域宽度（像素，正数）"));
        regionProps.put("height", ImageToolSupport.typedProperty("integer", "区域高度（像素，正数）"));
        Map<String, Object> region = ImageToolSupport.typedProperty("object", "可选，观察区域（当前图像像素坐标，左上原点）；越界时本项失败，不影响其他项");
        region.put("properties", regionProps);
        region.put("required", List.of("x", "y", "width", "height"));
        itemProps.put("region", region);
        itemProps.put("rotation", ImageToolSupport.typedProperty("integer", "可选，顺时针旋转角度（度），缺省 0"));
        itemProps.put("clarity",
                ImageToolSupport.typedProperty("string", "可选，清晰度预设 default/low/high，缺省 default；封顶最长边并套用预设质量，只缩不放"));
        itemProps.put("min_side",
                ImageToolSupport.typedProperty("integer", "可选，仅在给出 region 时生效：裁剪后最长边不足该值则等比放大到该值（插值放大，不恢复原图没有的细节），默认 "
                        + ImageToolSupport.DEFAULT_MIN_SIDE + "；传 0 关闭放大"));

        Map<String, Object> itemSchema = new LinkedHashMap<>();
        itemSchema.put("type", "object");
        itemSchema.put("properties", itemProps);
        itemSchema.put("required", List.of("source"));

        Map<String, Object> properties = new LinkedHashMap<>();
        Map<String, Object> images = ImageToolSupport.typedProperty("array",
                "图片列表，按输入顺序返回；单批最多 " + MAX_IMAGES_PER_CALL + " 张，超限显式失败，不自动拆批");
        images.put("items", itemSchema);
        properties.put("images", images);

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("images"));

        return ToolCard.builder().id(cardId).name(TOOL_NAME)
                .description("观察一张或多张图片并返回给当前模型。每项 source 必填（本地路径、http(s) URL、"
                        + "data URL 或 asset:<assetId>），description/region/rotation/clarity/min_side 可选；"
                        + "按原输入顺序返回有序 items 与图片，单项失败不取消其他项，全部失败才整体失败。" + "带 region 时裁剪后最长边不足 min_side（默认 "
                        + ImageToolSupport.DEFAULT_MIN_SIDE
                        + "）会等比放大到 min_side，item 以 interpolated/effectiveScale 如实标注为插值放大。")
                .inputParams(schema).build();
    }

    /**
     * Execute one batch observation call.
     *
     * @param inputs model provided parameters
     * @param kwargs additional invocation arguments
     * @return ordered per-item facts plus the multimodal compatibility channel
     */
    @Override
    public Object invoke(Map<String, Object> inputs, Map<String, Object> kwargs) {
        try {
            List<Map<String, Object>> requests = parseImages(inputs == null ? null : inputs.get("images"));
            return summarize(observeAll(requests));
        } catch (ImageMaterialException ex) {
            return ImageToolSupport.failure(ex);
        }
    }

    /**
     * Stream the complete batch result as a single item.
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
     * Parse and batch-validate the images parameter.
     *
     * @param raw images parameter value
     * @return non-empty request list within the batch cap
     * @throws ImageMaterialException with {@code CONTENT_INVALID} or
     *         {@code CONTENT_LIMIT_EXCEEDED} on contract violations
     */
    private List<Map<String, Object>> parseImages(Object raw) throws ImageMaterialException {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate", "images 不能为空，必须是对象数组");
        }
        if (list.size() > MAX_IMAGES_PER_CALL) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_LIMIT_EXCEEDED, "validate",
                    "images 超过单批上限 " + MAX_IMAGES_PER_CALL + " 张（实际 " + list.size() + "），不自动拆批");
        }
        List<Map<String, Object>> requests = new ArrayList<>(list.size());
        for (Object element : list) {
            if (!(element instanceof Map<?, ?> request)) {
                throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "validate",
                        "images 每项必须是包含 source 的对象");
            }
            requests.add(ImageToolSupport.stringKeyedMap(request));
        }
        return requests;
    }

    /**
     * Run all items under controlled parallelism, collecting in input order.
     *
     * @param requests parsed item requests
     * @return ordered item outcomes
     */
    private List<ItemOutcome> observeAll(List<Map<String, Object>> requests) {
        ExecutorService pool = newObservationPool(Math.min(PARALLELISM, requests.size()));
        try {
            List<Future<ItemOutcome>> futures = new ArrayList<>(requests.size());
            for (int i = 0; i < requests.size(); i++) {
                int index = i;
                Map<String, Object> request = requests.get(i);
                futures.add(pool.submit(() -> observeOne(index, request)));
            }
            return collectOrdered(futures, requests);
        } finally {
            pool.shutdown();
        }
    }

    /**
     * Create the bounded observation pool with named daemon workers.
     *
     * @param size worker count
     * @return executor whose threads carry a diagnostic name and never block JVM exit
     */
    private static ExecutorService newObservationPool(int size) {
        ThreadFactory delegate = Executors.defaultThreadFactory();
        AtomicInteger index = new AtomicInteger();
        ThreadFactory factory = runnable -> {
            Thread thread = delegate.newThread(runnable);
            thread.setName(THREAD_NAME_PREFIX + "-" + index.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        return new ThreadPoolExecutor(size, size, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), factory);
    }

    /**
     * Collect futures strictly in input order; completion order is irrelevant.
     *
     * @param futures  futures in input order
     * @param requests matching item requests, used to echo the source of a crash
     * @return ordered outcomes; items not started before an interrupt become cancelled
     */
    private List<ItemOutcome> collectOrdered(List<Future<ItemOutcome>> futures, List<Map<String, Object>> requests) {
        List<ItemOutcome> outcomes = new ArrayList<>(futures.size());
        boolean isInterrupted = false;
        for (int i = 0; i < futures.size(); i++) {
            Future<ItemOutcome> future = futures.get(i);
            if (isInterrupted) {
                future.cancel(false);
                outcomes.add(cancelledOutcome(i));
                continue;
            }
            try {
                outcomes.add(future.get());
            } catch (InterruptedException ex) {
                // Cooperative interrupt handling: cancel the items that never started and report
                // them as cancelled instead of re-raising the interrupt flag on this thread.
                isInterrupted = true;
                future.cancel(false);
                outcomes.add(cancelledOutcome(i));
            } catch (ExecutionException ex) {
                outcomes.add(crashedOutcome(i, requests.get(i), ex.getCause()));
            }
        }
        return outcomes;
    }

    /**
     * Observe one item; structured failures stay local while an unexpected crash travels
     * through the future, so that one item can never cancel the rest of the batch.
     *
     * @param index   original input position
     * @param request one images entry
     * @return the ordered item outcome
     */
    private ItemOutcome observeOne(int index, Map<String, Object> request) {
        String echo = ImageToolSupport.optionalText(request, "source").orElse("");
        try {
            String resolvedSource = ImageToolSupport.requiredSource(request);
            Optional<String> description = ImageToolSupport.optionalText(request, "description");
            ClarityPreset preset = resolveClarity(ImageToolSupport.optionalText(request, "clarity"));
            ItemOps itemOps = buildOps(request, preset);
            ImageToolSupport.ChainOutcome outcome = ImageToolSupport.runChain(services, resolvedSource, itemOps.ops(),
                    EncodeOptions.auto(preset.quality()));
            return successOutcome(index, echo, description, outcome, itemOps);
        } catch (ImageMaterialException ex) {
            return failedOutcome(index, echo, ex.getReason(), ex.getStage(), ex.getMessage());
        }
    }

    /**
     * Compose the per-item operation chain in the canonical order.
     *
     * <p>The clarity cap never undoes an explicitly requested minimum side floor:
     * when the floor enlarged the crop, the cap is raised to at least that floor.</p>
     *
     * @param request one images entry
     * @param preset  resolved clarity preset
     * @return the composed chain with its upscale facts
     * @throws ImageMaterialException with {@code CONTENT_INVALID} on malformed parameters
     */
    private ItemOps buildOps(Map<String, Object> request, ClarityPreset preset) throws ImageMaterialException {
        List<TransformOp> ops = new ArrayList<>(4);
        int croppedLongestSide = 0;
        Object region = request.get("region");
        if (region != null) {
            TransformOp.Crop crop = ImageToolSupport.parseRegion(region);
            ops.add(crop);
            croppedLongestSide = Math.max(crop.width(), crop.height());
        }
        int rotation = ImageToolSupport.optionalInt(request, "rotation", 0);
        ops.add(new TransformOp.Rotate(rotation));
        int minSide = ImageToolSupport.minSideOr(request, "min_side", ImageToolSupport.DEFAULT_MIN_SIDE);
        boolean isInterpolated = ImageToolSupport.appendMinSideFloor(ops, croppedLongestSide, minSide);
        int cap = isInterpolated ? Math.max(preset.maxSide(), minSide) : preset.maxSide();
        ops.add(new TransformOp.Resize(ResizeMode.LONGEST_EDGE, cap, true));
        return new ItemOps(ops, minSide, isInterpolated, croppedLongestSide);
    }

    /**
     * Composed chain of one item with its minimum side floor facts.
     *
     * @param ops                operations in application order
     * @param minSide            effective floor in pixels, zero when disabled
     * @param isInterpolated     whether the floor enlarged the crop
     * @param croppedLongestSide longest side of the crop, zero when no region was given
     */
    private record ItemOps(List<TransformOp> ops, int minSide, boolean isInterpolated, int croppedLongestSide) {
    }

    /**
     * Resolve the clarity preset, defaulting to {@code DEFAULT}.
     *
     * @param clarity clarity parameter value, empty when absent
     * @return the resolved preset
     * @throws ImageMaterialException with {@code CONTENT_INVALID} on an unknown preset name
     */
    private static ClarityPreset resolveClarity(Optional<String> clarity) throws ImageMaterialException {
        if (clarity.isEmpty()) {
            return ClarityPreset.DEFAULT;
        }
        return ClarityPreset.parse(clarity.get());
    }

    /**
     * Build the success outcome of one item.
     *
     * @param index       original input position
     * @param sourceEcho  source string as provided
     * @param description optional description, empty when absent
     * @param outcome     chain outcome
     * @param itemOps     composed chain with its upscale facts
     * @return item fact block paired with its multimodal entry
     */
    private ItemOutcome successOutcome(int index, String sourceEcho, Optional<String> description,
            ImageToolSupport.ChainOutcome outcome, ItemOps itemOps) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("index", index);
        item.put("status", "success");
        item.put("source", sourceEcho);
        description.ifPresent(value -> item.put("description", value));
        item.put("asset", ImageToolSupport.assetInfo(outcome.ref(), outcome.asset(), outcome.isCacheHit()));
        item.put("transform", ImageToolSupport.transformInfo(outcome.ref(), outcome.asset()));
        if (itemOps.croppedLongestSide() > 0) {
            item.putAll(ImageToolSupport.upscaleFacts(itemOps.croppedLongestSide(), itemOps.minSide(),
                    itemOps.isInterpolated()));
        }
        String label = description.orElse(TOOL_NAME + "[" + index + "]");
        Map<String, Object> multimodalItem = ImageToolSupport.multimodalItem(sourceEcho, label, outcome.asset());
        return new ItemOutcome(item, multimodalItem);
    }

    /**
     * Build the failed outcome of one item.
     *
     * @param index      original input position
     * @param sourceEcho source string as provided
     * @param reason     structured failure reason
     * @param stage      pipeline stage
     * @param message    human readable message
     * @return item fact block without a multimodal entry
     */
    private ItemOutcome failedOutcome(int index, String sourceEcho, String reason, String stage, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("reason", reason);
        error.put("stage", stage);
        error.put("message", message);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("index", index);
        item.put("status", "failed");
        item.put("source", sourceEcho);
        item.put("error", error);
        return new ItemOutcome(item, null);
    }

    /**
     * Build the cancelled outcome of one item not started before an interrupt.
     *
     * @param index original input position
     * @return item fact block with cancelled status
     */
    private ItemOutcome cancelledOutcome(int index) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("reason", "EXECUTION_CANCELLED");
        error.put("stage", "batch");
        error.put("message", "批次被中断，该项未执行");
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("index", index);
        item.put("status", "cancelled");
        item.put("source", "");
        item.put("error", error);
        return new ItemOutcome(item, null);
    }

    /**
     * Build the failed outcome for an unexpected execution crash.
     *
     * @param index   original input position
     * @param request one images entry, used to echo the source
     * @param cause   underlying cause, may be null
     * @return item fact block with failed status
     */
    private ItemOutcome crashedOutcome(int index, Map<String, Object> request, Throwable cause) {
        String echo = ImageToolSupport.optionalText(request, "source").orElse("");
        String message = cause == null ? "未知执行错误" : String.valueOf(cause.getMessage());
        return failedOutcome(index, echo, MaterialReasons.IMAGE_PROCESS_FAILED, "execute", message);
    }

    /**
     * Summarize ordered outcomes into the tool output.
     *
     * @param outcomes ordered item outcomes
     * @return success when at least one item succeeded, failure when all failed
     */
    private ToolOutput summarize(List<ItemOutcome> outcomes) {
        List<Map<String, Object>> items = new ArrayList<>(outcomes.size());
        List<Map<String, Object>> multimodal = new ArrayList<>();
        int succeeded = 0;
        int cancelled = 0;
        int failed = 0;
        for (ItemOutcome outcome : outcomes) {
            items.add(outcome.item());
            String status = String.valueOf(outcome.item().get("status"));
            if (outcome.multimodalItem() != null) {
                multimodal.add(outcome.multimodalItem());
                succeeded++;
            } else if ("cancelled".equals(status)) {
                cancelled++;
            } else {
                failed++;
            }
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("multimodal", multimodal);
        data.put("items", items);
        data.put("total", items.size());
        data.put("succeeded", succeeded);
        data.put("failed", failed);
        data.put("cancelled", cancelled);
        data.put("count", multimodal.size());
        if (succeeded == 0) {
            return new ToolOutput(false, data, "全部 " + items.size() + " 张图片观察失败, 首个原因: " + firstErrorMessage(outcomes));
        }
        return new ToolOutput(true, data, null);
    }

    /**
     * Find the first per-item error summary for the batch failure message.
     *
     * @param outcomes ordered item outcomes
     * @return readable first error, or a fixed note when unavailable
     */
    private static String firstErrorMessage(List<ItemOutcome> outcomes) {
        for (ItemOutcome outcome : outcomes) {
            Object error = outcome.item().get("error");
            if (error instanceof Map<?, ?> errorMap) {
                return errorMap.get("reason") + ": " + errorMap.get("message");
            }
        }
        return "无逐项错误信息";
    }
}
