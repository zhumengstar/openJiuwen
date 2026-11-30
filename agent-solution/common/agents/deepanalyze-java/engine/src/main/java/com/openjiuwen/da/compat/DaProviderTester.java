/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * provider 连通性探测（DA /providers/:id/test 同源语义）。
 *
 * <p>探测策略与 DA 一致：anthropic-compatible 走 POST {endpoint}/messages
 * （x-api-key + anthropic-version 头，15 秒超时）；其余走 OpenAI 兼容——先
 * GET {endpoint}/models（8 秒，命中且模型不在列表时附 warning 但保持成功），
 * 不可达则兜底 POST {endpoint}/chat/completions 最小探测（15 秒，HTTP 200 但
 * 响应体携带错误仍判失败）。连接异常归 success=false + 异常消息。</p>
 *
 * @since 0.1.1
 */
public class DaProviderTester {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaProviderTester.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Duration MODELS_TIMEOUT = Duration.ofSeconds(8L);

    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(15L);

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(PROBE_TIMEOUT).build();

    /**
     * 探测一个 provider。
     *
     * @param provider provider 配置
     * @return 探测结果（DA 同源字段：success/status/models/warning/error）
     */
    public Map<String, Object> test(DaProviderConfig provider) {
        DaProviderConfig normalized = new DaProviderConfig(provider.id(), provider.name(), provider.type(),
                stripTrailingSlash(provider.endpoint()), provider.apiKey(), provider.model());
        if ("anthropic-compatible".equals(normalized.type())) {
            return probeAnthropic(normalized);
        }
        Optional<HttpResponse<String>> models = sendGet(normalized.endpoint() + "/models", normalized.apiKey(),
                MODELS_TIMEOUT);
        if (models.isPresent() && models.get().statusCode() < 400) {
            return modelsSuccess(normalized, models.get());
        }
        return probeChat(normalized);
    }

    private Map<String, Object> probeAnthropic(DaProviderConfig provider) {
        Map<String, Object> body = pingBody(provider);
        Optional<HttpResponse<String>> response = sendPost(provider.endpoint() + "/messages", provider.apiKey(),
                body, PROBE_TIMEOUT, true);
        if (response.isEmpty()) {
            return failure(null, "connection failed");
        }
        HttpResponse<String> resp = response.get();
        if (resp.statusCode() < 400) {
            return success(resp.statusCode(), List.of(provider.model()), null);
        }
        return failure(resp.statusCode(), "HTTP " + resp.statusCode() + ": " + abbreviate(resp.body()));
    }

    private Map<String, Object> modelsSuccess(DaProviderConfig provider, HttpResponse<String> response) {
        List<String> models = parseModelIds(response.body());
        String warning = null;
        if (!provider.model().isEmpty() && !models.isEmpty() && !models.contains(provider.model())) {
            warning = "端点可达，但模型 \"" + provider.model() + "\" 不在 provider 的模型列表中，请确认模型名是否正确。"
                    + "可用模型（前 10 个）: " + String.join(", ", models.stream().limit(10L).toList());
        }
        return success(response.statusCode(), models, warning);
    }

    private Map<String, Object> probeChat(DaProviderConfig provider) {
        Optional<HttpResponse<String>> response = sendPost(provider.endpoint() + "/chat/completions",
                provider.apiKey(), pingBody(provider), PROBE_TIMEOUT, false);
        if (response.isEmpty()) {
            return failure(null, "connection failed");
        }
        HttpResponse<String> resp = response.get();
        if (resp.statusCode() >= 400) {
            return failure(resp.statusCode(), "HTTP " + resp.statusCode() + ": " + abbreviate(resp.body()));
        }
        Optional<String> bodyError = extractBodyError(resp.body());
        if (bodyError.isPresent()) {
            return failure(resp.statusCode(), "HTTP " + resp.statusCode() + " 但响应体携带错误: "
                    + abbreviate(bodyError.get()));
        }
        return success(resp.statusCode(), List.of(provider.model()), null);
    }

    private Optional<HttpResponse<String>> sendGet(String url, String apiKey, Duration timeout) {
        HttpRequest.Builder builder = HttpRequest.newBuilder().uri(URI.create(url)).timeout(timeout).GET();
        if (!apiKey.isEmpty()) {
            builder.header("Authorization", "Bearer " + apiKey);
        }
        return send(builder.build());
    }

    private Optional<HttpResponse<String>> sendPost(String url, String apiKey, Map<String, Object> body,
            Duration timeout, boolean isAnthropic) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder().uri(URI.create(url)).timeout(timeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)));
            if (isAnthropic) {
                builder.header("x-api-key", apiKey).header("anthropic-version", "2023-06-01");
            } else if (!apiKey.isEmpty()) {
                builder.header("Authorization", "Bearer " + apiKey);
            } else {
                LOGGER.debug("provider probe without auth header: {}", url);
            }
            return send(builder.build());
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            LOGGER.warn("provider probe body serialization failed: {}", failure.getMessage());
            return Optional.empty();
        }
    }

    private Optional<HttpResponse<String>> send(HttpRequest request) {
        try {
            return Optional.of(client.send(request, HttpResponse.BodyHandlers.ofString()));
        } catch (IOException failure) {
            LOGGER.debug("provider probe io failure {}: {}", request.uri(), failure.getMessage());
            return Optional.empty();
        } catch (InterruptedException failure) {
            LOGGER.debug("provider probe interrupted {}: {}", request.uri(), failure.getMessage());
            return Optional.empty();
        } catch (IllegalArgumentException failure) {
            LOGGER.warn("provider probe bad request {}: {}", request.uri(), failure.getMessage());
            return Optional.empty();
        }
    }

    private static Map<String, Object> pingBody(DaProviderConfig provider) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", provider.model().isEmpty() ? "default" : provider.model());
        body.put("messages", List.of(Map.of("role", "user", "content", "ping")));
        body.put("max_tokens", 5);
        return body;
    }

    private static List<String> parseModelIds(String body) {
        try {
            Object parsed = MAPPER.readValue(body, Object.class);
            if (parsed instanceof Map<?, ?> map && map.get("data") instanceof List<?> data) {
                List<String> ids = new ArrayList<>();
                for (Object item : data) {
                    if (item instanceof Map<?, ?> model && model.get("id") instanceof String id) {
                        ids.add(id);
                    }
                }
                return ids;
            }
            return List.of();
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            return List.of();
        }
    }

    private static Optional<String> extractBodyError(String body) {
        try {
            Object parsed = MAPPER.readValue(body, Object.class);
            if (parsed instanceof Map<?, ?> map && map.get("error") != null) {
                return Optional.of(String.valueOf(map.get("error")));
            }
            return Optional.empty();
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            return Optional.empty();
        }
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= 200 ? text : text.substring(0, 200);
    }

    private static String stripTrailingSlash(String endpoint) {
        String result = endpoint;
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

    private static Map<String, Object> success(int status, List<String> models, String warning) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", true);
        result.put("status", status);
        result.put("models", models);
        if (warning != null) {
            result.put("warning", warning);
        }
        return result;
    }

    private static Map<String, Object> failure(Integer status, String error) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("success", false);
        if (status != null) {
            result.put("status", status);
        }
        result.put("error", error);
        return result;
    }
}
