/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.common.json;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 全局静态单例 Jackson 工具，消灭各处手动 new ObjectMapper()。
 *
 * <p><b>与全局 SNAKE_CASE 的分工（重要）</b>：本类的 mapper 保持 Jackson <b>默认命名策略</b>，
 * 只用于<b>内部 JSON 串</b>的序列化/解析——如 messages.tool_calls 落库串、
 * app_config KV 值、LLM extraFields 模板解析等。这些内部串的键名必须保持稳定
 * （DB 里已有存量数据），不能随对外契约的命名策略变化。</p>
 *
 * <p>对外 HTTP 契约的 snake_case 由 wealthpilot-boot 的 JacksonConfig
 * （Jackson2ObjectMapperBuilderCustomizer）定制 Spring MVC 专用 ObjectMapper 保证，
 * 两者职责分离，<b>禁止</b>把本 mapper 注入 MVC 层，也禁止给它设置命名策略。</p>
 *
 * @since 0.1.0
 */
public final class JsonUtils {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final TypeReference<LinkedHashMap<String, Object>> MAP_TYPE =
            new TypeReference<>() {
            };

    private JsonUtils() {
    }

    /**
     * 共享单例 mapper（默认命名策略，线程安全）。需要精细控制（如 catch 受检异常）时直接使用。
     *
     * @return result
     */
    public static ObjectMapper mapper() {
        return MAPPER;
    }

    /**
     * 序列化为 JSON 串；失败抛 UncheckedIOException（调用方无需处理受检异常）。
     *
     * @param value value
     * @return result
     */
    public static String writeValueAsString(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException("JSON 序列化失败", e);
        }
    }

    /**
     * 解析为 JsonNode；失败抛 UncheckedIOException。
     *
     * @param json json
     * @return result
     */
    public static JsonNode readTree(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException("JSON 解析失败", e);
        }
    }

    /**
     * 解析为 LinkedHashMap（保持键序）；null/空白 → 空 Map；非法 JSON 抛 UncheckedIOException。
     * 用 LinkedHashMap 而非 Map.of：透传场景要求保持原始键顺序且允许 null 值。
     */
    public static Map<String, Object> toMap(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            LinkedHashMap<String, Object> result = MAPPER.readValue(json, MAP_TYPE);
            return result == null ? new LinkedHashMap<>() : result;
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException("JSON 解析失败", e);
        }
    }
}
