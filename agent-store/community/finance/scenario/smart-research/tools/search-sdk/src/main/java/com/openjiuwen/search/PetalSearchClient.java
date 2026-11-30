/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.search;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Petal 联网增强搜索客户端。
 * 
 * <p>POST {@code {base-url}/ai-tools/web-search}，解析顶层 {@code web_pages[]}，
 * 取每条 {@code title}+{@code summary}。凭证走环境变量 {@code PETAL_SEARCH_API_KEY}，不入仓。
 * 
 * <p>总是装配（多源并存），是否可用由 {@link SearchRouter} 按 {@code petal.search.api-key} 是否配置过滤。
 *
 * @since v1.0.0
 */
@Component
public class PetalSearchClient extends BaseWebSearchClient {
    @Value("${petal.search.base-url:__YOUR_BASE_URL__}")
    private String baseUrl;
    @Value("${petal.search.api-key:}")
    private String apiKey;
    @Value("${petal.search.timeout-seconds:30}")
    private int timeoutSeconds;
    @Value("${petal.search.count:5}")
    private int count;

    /** 启用维度（key 已配≠启用；mock/占位 key 置 false 不进路由表）。 */
    @Value("${petal.search.enabled:true}")
    private boolean isEnabled = true;

    @Override
    protected String name() {
        return "petal";
    }
    @Override
    protected String baseUrl() {
        return baseUrl;
    }
    @Override
    protected String apiKey() {
        return apiKey;
    }
    @Override
    protected int timeoutSeconds() {
        return timeoutSeconds;
    }
    @Override
    public boolean isEnabled() {
        return isEnabled;
    }

    @Override
    protected String buildBody(String keyword) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", keyword);
        body.put("count", count);
        body.put("freshness", "oneYear");
        // content=false 只要摘要，避免正文撑爆素材
        body.put("content", false);
        return M.writeValueAsString(body);
    }

    @Override
    protected String parseResults(String json) throws IOException {
        JsonNode value = M.readTree(json).path("web_pages");
        if (!value.isArray() || value.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        Iterator<JsonNode> it = value.elements();
        while (it.hasNext()) {
            JsonNode item = it.next();
            String title = item.path("title").asText("");
            String summary = item.path("summary").asText("");
            String url = extractUrl(item);
            if (sb.length() > 0) {
                sb.append("\n\n");
            }
            sb.append("标题：").append(title).append("\n摘要：").append(summary);
            if (!url.isEmpty()) {
                sb.append("\n链接：").append(url);
            }
        }
        return sb.toString();
    }

    /**
     * 提取条目 URL，兼容 url/link/source 字段名；无则返回空串。 
     *
     * @param item 条目。
     * @return 返回处理结果。
     */
    private static String extractUrl(JsonNode item) {
        for (String field : new String[]{"url", "link", "source"}) {
            String v = item.path(field).asText("");
            if (!v.isEmpty() && v.startsWith("http")) {
                return v;
            }
        }
        return "";
    }
}
