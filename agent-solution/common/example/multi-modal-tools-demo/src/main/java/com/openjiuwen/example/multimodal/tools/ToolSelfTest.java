/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multimodal.tools;

import com.openjiuwen.agents.multimodal.MultimodalObservationTools;
import com.openjiuwen.agents.multimodal.ObservationToolServices;
import com.openjiuwen.agents.multimodal.desktop.LocalRobotConnector;
import com.openjiuwen.agents.multimodal.tools.ImageCropTool;
import com.openjiuwen.agents.multimodal.tools.ImageObserveTool;
import com.openjiuwen.agents.multimodal.tools.ImageResizeTool;
import com.openjiuwen.agents.multimodal.tools.ImageRotateTool;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.harness.tools.ToolOutput;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 不经过 Agent，直接调用各工具，检查工具链路与图片资产在工具之间的传递。
 *
 * <p>图片工具无需模型即可运行；{@code document_extract} 与 {@code vote_answer} 需要真实视觉模型，
 * 只在配置了 API Key 时调用，并按「先提取、再把提取结果作为 context 投票」的两阶段方式串联。
 * 打印结果时把 base64 图片替换为长度说明，避免刷屏。</p>
 *
 * @since 2026-10-22
 */
public final class ToolSelfTest {
    private static final Logger LOG = LoggerFactory.getLogger(ToolSelfTest.class);
    private static final String DATA_URL_KEY = "data_url";

    private final ObservationToolServices services = ObservationToolServices.createDefault();
    private final List<Step> steps = new ArrayList<>();

    /**
     * 单步结果。
     *
     * @param tool    工具名
     * @param success 是否成功
     * @param data    脱敏后的结果数据
     * @since 2026-10-22
     */
    public record Step(String tool, boolean success, Object data) {
    }

    /**
     * 依次调用 image_observe、image_crop、image_rotate、image_resize、desktop_screenshot，
     * 配置了模型时再对裁剪结果调用 document_extract，并把提取结果作为 context 调用 vote_answer。
     *
     * @param image    图片来源
     * @param region   image_crop 的裁剪区域（x/y/width/height，原图像素）
     * @param question vote_answer 使用的问题
     * @param config   模型配置，无 API Key 时跳过 document_extract 与 vote_answer
     * @return 各步结果
     * @throws Exception 工具调用抛出异常时透传（工具的业务失败以 success=false 返回，不走异常）
     */
    public List<Step> run(String image, Map<String, Integer> region, String question, DemoModelConfig config)
            throws Exception {
        call(new ImageObserveTool(services),
                Map.of("images", List.of(Map.of("source", image, "description", "whole page"))));
        Step crop = call(new ImageCropTool(services),
                Map.of("source", image, "region", region, "description", "region of interest"));
        Optional<String> cropped = assetSource(crop);
        call(new ImageRotateTool(services), Map.of("source", image, "angle", 90, "description", "read vertical note"));
        call(new ImageResizeTool(services), Map.of("source", image, "longest_edge", 800));
        call(MultimodalObservationTools.createDesktopScreenshotTool(services, new LocalRobotConnector()), Map.of());
        if (config.hasApiKey() && cropped.isPresent()) {
            List<String> images = List.of(cropped.get());
            Step extract = call(MultimodalObservationTools.createDocumentExtractTool(services,
                    config.buildExtractModel()), Map.of("images", images));
            Map<String, Object> voteInputs = new LinkedHashMap<>();
            voteInputs.put("question", question);
            voteInputs.put("images", images);
            extractText(extract).ifPresent(text -> voteInputs.put("context", text));
            call(MultimodalObservationTools.createVoteTool(services, config.buildVoteModel()), voteInputs);
        } else {
            LOG.info("[document_extract, vote_answer] skipped: needs VISION_API_KEY and a successful image_crop");
        }
        return List.copyOf(steps);
    }

    /**
     * 调用一个工具并记录结果。
     *
     * @param tool   工具
     * @param inputs 入参
     * @return 本步结果
     * @throws Exception 工具调用抛出异常时透传
     */
    private Step call(Tool tool, Map<String, Object> inputs) throws Exception {
        String name = tool.getCard().getName();
        Object raw = tool.invoke(inputs, Map.of());
        Step step;
        if (raw instanceof ToolOutput output) {
            step = new Step(name, output.isSuccess(), redact(output.getData()));
        } else {
            step = new Step(name, false, "unexpected result type: " + raw);
        }
        LOG.info("[{}] success={} data={}", name, step.success(), step.data());
        steps.add(step);
        return step;
    }

    /**
     * 从成功的图片工具结果中取出 {@code asset:<assetId>} 引用。
     *
     * @param step 工具结果
     * @return 资产引用，取不到时为空
     */
    static Optional<String> assetSource(Step step) {
        if (!step.success() || !(step.data() instanceof Map<?, ?> data)) {
            return Optional.empty();
        }
        if (data.get("asset") instanceof Map<?, ?> asset && asset.get("assetId") != null) {
            return Optional.of("asset:" + asset.get("assetId"));
        }
        return Optional.empty();
    }

    /**
     * 从成功的 document_extract 结果中取出提取文本，供 vote_answer 的 context 使用。
     *
     * @param step 工具结果
     * @return 提取文本，取不到时为空
     */
    static Optional<String> extractText(Step step) {
        if (step.success() && step.data() instanceof Map<?, ?> data && data.get("extract") instanceof String text
                && !text.isBlank()) {
            return Optional.of(text);
        }
        return Optional.empty();
    }

    /**
     * 递归复制结果数据，把 data URL 替换为长度说明。
     *
     * @param value 原始数据
     * @return 脱敏后的数据
     */
    static Object redact(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            map.forEach((key, element) -> {
                String name = String.valueOf(key);
                if (DATA_URL_KEY.equals(name) && element instanceof String url) {
                    copy.put(name, "<data url, " + url.length() + " chars>");
                } else {
                    copy.put(name, redact(element));
                }
            });
            return copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object element : list) {
                copy.add(redact(element));
            }
            return copy;
        }
        return value;
    }
}
