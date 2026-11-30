/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.multimodal.audit;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.harness.tools.ToolOutput;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 批量加载图片工具：接收图片路径列表，读取本地图片或使用HTTP URL，
 * 返回ReActAgent可识别的multimodal格式，使视觉模型在下一轮对话中直接看到图片。
 *
 * <p>输出格式必须满足ReActAgent.iterMultimodalImageItems的筛选条件：
 * data.multimodal列表中每个item为Map，type == "image"，data_url以"data:image/"开头。</p>
 *
 * @since 2026-09-07
 */
public class LoadImagesTool extends Tool {
    private static final Logger LOG = LoggerFactory.getLogger(LoadImagesTool.class);

    private static final int MAX_IMAGES = 20;

    // 实例级已成功加载路径集合：用于拦截“同一子agent内重复加载”。
    // 每个视觉子agent持独立实例，因此不同子agent之间互不干扰。
    private final Set<String> loadedPaths = ConcurrentHashMap.newKeySet();

    public LoadImagesTool(String cardId) {
        super(buildCard(cardId));
    }

    /**
     * 构造工具卡片定义。
     *
     * @param cardId 工具卡片ID
     * @return 工具卡片
     */
    private static ToolCard buildCard(String cardId) {
        Map<String, Object> pathsProp = new LinkedHashMap<>();
        pathsProp.put("type", "array");
        pathsProp.put("description", "图片路径或URL列表，支持本地绝对路径、相对路径、http(s) URL");

        Map<String, Object> labelsProp = new LinkedHashMap<>();
        labelsProp.put("type", "array");
        labelsProp.put("description", "可选，图片标签列表（如\"图片1\",\"身份证正面\"），顺序与paths对应");

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("paths", pathsProp);
        properties.put("labels", labelsProp);

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("paths"));

        return ToolCard.builder()
                .id(cardId)
                .name("LoadImagesTool")
                .description("加载一张或多张图片（支持本地路径或HTTP URL），返回图片内容供AI视觉分析")
                .inputParams(schema)
                .build();
    }

    /**
     * 工具执行入口：加载图片并返回 multimodal 数据。
     *
     * @param inputs 模型传入参数，包含paths与可选labels
     * @param kwargs 附加关键字参数
     * @return 工具执行结果
     */
    @Override
    public Object invoke(Map<String, Object> inputs, Map<String, Object> kwargs) {
        Object rawPaths = inputs == null ? null : inputs.get("paths");
        Object rawLabels = inputs == null ? null : inputs.get("labels");

        // 打印模型实际传入的完整参数（含可能的占位符），用于定位“模型为什么填错路径”
        LOG.info("=== [LOAD_IMAGES_TOOL] received model inputs ===");
        LOG.info("  paths={}", rawPaths);
        LOG.info("  labels={}", rawLabels);
        LOG.info("=== [LOAD_IMAGES_TOOL] inputs print end ===");

        if (!(rawPaths instanceof List<?> pathsList) || pathsList.isEmpty()) {
            return ToolOutput.builder().success(false).error("paths参数不能为空，必须是图片路径数组").build();
        }
        if (pathsList.size() > MAX_IMAGES) {
            return ToolOutput.builder().success(false)
                    .error("单次最多加载" + MAX_IMAGES + "张图片，本次传入" + pathsList.size() + "张").build();
        }

        List<?> labelsList = rawLabels instanceof List<?> list ? list : List.of();

        // 归一化本次请求的路径，用于去重判断
        List<String> requestedPaths = new ArrayList<>();
        for (Object p : pathsList) {
            String pathOrUrl = String.valueOf(p).trim();
            if (pathOrUrl.isEmpty()) {
                return ToolOutput.builder().success(false).error("paths参数包含空路径").build();
            }
            requestedPaths.add(pathOrUrl);
        }

        // 去重：本次所有路径均已成功加载过，说明是同一子agent内的重复调用，直接返回提示而非再次返回base64
        if (loadedPaths.containsAll(requestedPaths)) {
            LOG.info("=== [LOAD_IMAGES_TOOL] duplicate load detected, return hint without reload ===");
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("loaded", List.of("图片已加载完成，请立即基于已有图片内容输出审核结果，禁止再次调用 load_images"));
            data.put("count", 0);
            data.put("multimodal", List.of());
            return ToolOutput.builder().success(true).data(data).build();
        }

        return loadImages(requestedPaths, labelsList);
    }

    /**
     * 加载图片，并仅在本批次全部成功后记录路径。
     *
     * @param requestedPaths 已归一化的图片路径
     * @param labelsList 可选图片标签
     * @return 图片加载结果
     */
    private ToolOutput loadImages(List<String> requestedPaths, List<?> labelsList) {
        List<String> loaded = new ArrayList<>();
        List<Map<String, Object>> multimodal = new ArrayList<>();
        List<String> successPaths = new ArrayList<>();

        for (int i = 0; i < requestedPaths.size(); i++) {
            String pathOrUrl = requestedPaths.get(i);
            String label = i < labelsList.size() ? String.valueOf(labelsList.get(i)) : "图片" + (i + 1);

            try {
                Map<String, Object> imageItem = buildImageItem(pathOrUrl, label);
                multimodal.add(imageItem);
                loaded.add(label + ": " + pathOrUrl);
                successPaths.add(pathOrUrl);
            } catch (IOException ex) {
                return ToolOutput.builder().success(false)
                        .error("加载图片失败[" + label + " - " + pathOrUrl + "]: " + ex.getMessage()).build();
            }
        }

        // 仅记录成功加载的路径，避免占位符/失败路径污染去重集合
        loadedPaths.addAll(successPaths);

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("loaded", loaded);
        data.put("count", multimodal.size());
        data.put("multimodal", multimodal);
        return ToolOutput.builder().success(true).data(data).build();
    }

    /**
     * Stream the complete image-loading result as a single item.
     *
     * @param inputs image paths and optional labels
     * @param kwargs additional invocation arguments
     * @return an iterator containing the tool result
     */
    @Override
    public Iterator<Object> stream(Map<String, Object> inputs, Map<String, Object> kwargs) {
        return List.of(invoke(inputs, kwargs)).iterator();
    }

    /**
     * 构造单张图片的 multimodal 条目。
     *
     * @param pathOrUrl 图片路径或URL
     * @param label     图片标签
     * @return multimodal 条目
     * @throws IOException 图片读取或压缩失败时抛出
     */
    private Map<String, Object> buildImageItem(String pathOrUrl, String label) throws IOException {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", "image");
        item.put("source_path", pathOrUrl);
        item.put("label", label);
        // 读取+压缩+base64 走共享缓存（pipeline 已预加载），三个视觉子 agent 复用同一份压缩结果
        item.put("data_url", AuditImageCache.dataUrl(pathOrUrl));
        return item;
    }
}
