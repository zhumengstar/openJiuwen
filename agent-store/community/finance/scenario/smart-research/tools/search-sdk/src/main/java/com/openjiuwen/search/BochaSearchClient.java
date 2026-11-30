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
 * 博查2 网页搜索客户端。
 * 
 * <p>POST {@code /v1/web-search}，解析 {@code data.webPages.value[]}，
 * 取每条 {@code name}+{@code summary}。凭证走环境变量 {@code BOCHA_API_KEY}，不入仓。
 * 
 * <p>总是装配（多源并存），是否可用由 {@link SearchRouter} 按 {@code bocha.api-key} 是否配置过滤。
 *
 * @since v1.0.0
 */
@Component
public class BochaSearchClient extends BaseWebSearchClient {
    @Value("${bocha.base-url:__YOUR_BASE_URL__}")
    private String baseUrl;
    @Value("${bocha.api-key:}")
    private String apiKey;
    @Value("${bocha.timeout-seconds:30}")
    private int timeoutSeconds;
    @Value("${bocha.count:5}")
    private int count;

    /** 启用维度（key 已配≠启用；mock/占位 key 置 false 不进路由表）。 */
    @Value("${bocha.enabled:true}")
    private boolean isEnabled = true;

    @Override
    protected String name() {
        return "bochaai";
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
        body.put("summary", true);
        body.put("freshness", "oneYear");
        return M.writeValueAsString(body);
    }

    @Override
    protected String parseResults(String json) throws IOException {
        JsonNode value = M.readTree(json).path("data").path("webPages").path("value");
        if (!value.isArray() || value.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        Iterator<JsonNode> it = value.elements();
        while (it.hasNext()) {
            JsonNode item = it.next();
            String name = item.path("name").asText("");
            String summary = item.path("summary").asText(item.path("snippet").asText(""));
            appendItem(sb, name, summary);
        }
        return sb.toString();
    }
}
