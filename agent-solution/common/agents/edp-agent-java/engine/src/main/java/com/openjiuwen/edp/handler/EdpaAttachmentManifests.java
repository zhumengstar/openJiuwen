/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.handler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 附件 manifest 装饰器：把 run_context.request_parts 渲染为轻量清单追加进 query，
 * 使 LLM 能看到文件/数据附件并在委托工具调用中引用它们。
 *
 * <p>raw 文件内容从不内联进 query：raw 条目只携带 1-based 的 {@code attachmentRef} 索引，
 * 委托 rail（VersatileDelegateRail / SubagentDelegateRail）在构造出站 A2A parts 时
 * 再从 run_context.request_parts 解析还原完整 base64。url/data 附件本身轻量，直接内联值。</p>
 *
 * <p>inputs 契约（与 runtime JiuwenCoreAgentHandler.buildInputs 的产物对齐）：</p>
 * <ul>
 *     <li>{@code query}：String 文本查询，装饰目标；非 String（如 InteractiveInput）时跳过</li>
 *     <li>{@code run_context.request_parts}：List&lt;Map&gt;，非文本 parts（kind=raw/url/data）</li>
 * </ul>
 *
 * @since 2026-09-10
 */
public final class EdpaAttachmentManifests {
    private static final Logger LOGGER = LoggerFactory.getLogger(EdpaAttachmentManifests.class);

    /**
     * runner inputs 中回调上下文的键（与 runtime JiuwenCoreAgentHandler 对齐）。
     */
    private static final String INPUT_RUN_CONTEXT = "run_context";

    /**
     * run_context 中原始请求 parts 的键（与 runtime JiuwenCoreAgentHandler 对齐）。
     */
    private static final String RUN_CONTEXT_REQUEST_PARTS = "request_parts";

    /**
     * runner inputs 中查询文本的键（与 runtime JiuwenCoreAgentHandler 对齐）。
     */
    private static final String INPUT_QUERY = "query";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private EdpaAttachmentManifests() {
    }

    /**
     * 就地装饰 runner inputs：把附件 manifest 追加到 query。
     *
     * <p>无 request_parts、query 非 String 或 parts 为空时不做任何修改。
     * 幂等性由调用方保证（每请求只执行一次）。</p>
     *
     * @param inputs runner inputs（会被原地修改）
     */
    public static void decorateInputs(Map<String, Object> inputs) {
        Object query = inputs.get(INPUT_QUERY);
        List<Map<String, Object>> requestParts = resolveRequestParts(inputs);
        if (requestParts.isEmpty() || (query != null && !(query instanceof String))) {
            return;
        }
        inputs.put(INPUT_QUERY, appendAttachmentManifest((String) query, requestParts));
    }

    /**
     * 从 inputs.run_context 中解析非文本 request parts。
     *
     * @param inputs runner inputs
     * @return request_parts 列表，结构不符或缺失时返回空列表
     */
    private static List<Map<String, Object>> resolveRequestParts(Map<String, Object> inputs) {
        if (!(inputs.get(INPUT_RUN_CONTEXT) instanceof Map<?, ?> runContext)
                || !(runContext.get(RUN_CONTEXT_REQUEST_PARTS) instanceof List<?> rawList)) {
            return List.of();
        }
        List<Map<String, Object>> parts = new ArrayList<>();
        for (Object item : rawList) {
            if (item instanceof Map<?, ?> part) {
                @SuppressWarnings("unchecked")
                Map<String, Object> typed = (Map<String, Object>) part;
                parts.add(typed);
            }
        }
        return parts;
    }

    /**
     * 把自描述附件清单追加到 query，使 LLM 能看到文件/数据 parts 并复制进委托工具调用。
     * raw 文件内容从不内联：raw 条目携带 attachmentRef 索引，由委托 rail 从
     * request_parts 解析还原。
     *
     * @param query 原始文本查询
     * @param requestParts 非文本 parts（raw/url/data）
     * @return 追加了 manifest 的 query
     */
    private static String appendAttachmentManifest(String query, List<Map<String, Object>> requestParts) {
        StringBuilder manifest = new StringBuilder(query != null ? query : "");
        manifest.append("\n\n[ATTACHMENTS]\n")
                .append("用户消息携带以下附件。委托查询（call_versatile / call_subagent）时，")
                .append("必须将此 JSON 数组原样填入 attachments 参数：\n[");
        for (int i = 0; i < requestParts.size(); i++) {
            if (i > 0) {
                manifest.append(",");
            }
            Map<String, Object> part = requestParts.get(i);
            Map<String, Object> entry = new LinkedHashMap<>();
            if ("raw".equals(part.get("kind"))) {
                entry.put("kind", "raw");
                entry.put("attachmentRef", i + 1);
                copyIfPresent(entry, part, "filename");
                copyIfPresent(entry, part, "mediaType");
                copyIfPresent(entry, part, "byteSize");
                manifest.append(toJson(entry)).append("（raw 附件保留 attachmentRef 字段即可，")
                        .append("内容由系统自动补全，请勿填写 bytesBase64）");
            } else {
                entry.put("kind", part.get("kind"));
                copyIfPresent(entry, part, "url");
                copyIfPresent(entry, part, "data");
                copyIfPresent(entry, part, "filename");
                copyIfPresent(entry, part, "mediaType");
                manifest.append(toJson(entry));
            }
        }
        manifest.append("]");
        return manifest.toString();
    }

    private static void copyIfPresent(Map<String, Object> target, Map<String, Object> source, String key) {
        Object value = source.get(key);
        if (value != null) {
            target.put(key, value);
        }
    }

    private static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            LOGGER.warn("Failed to serialize attachment manifest entry", ex);
            return "{}";
        }
    }
}
