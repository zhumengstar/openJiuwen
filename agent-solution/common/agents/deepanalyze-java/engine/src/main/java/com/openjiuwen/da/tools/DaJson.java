/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Optional;

/**
 * 引擎里工具入参、工具结果的 JSON 读写（各 rail 与工具共用一个 ObjectMapper）。
 *
 * @since 0.1.3
 */
public final class DaJson {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private DaJson() {
    }

    /**
     * 按 JSON 读文本。
     *
     * @param text JSON 文本
     * @return 读出的值；读不了或读出 JSON null 时为空
     */
    public static Optional<Object> parse(final String text) {
        try {
            return Optional.ofNullable(MAPPER.readValue(text, Object.class));
        } catch (JsonProcessingException ex) {
            return Optional.empty();
        }
    }

    /**
     * 按 JSON 读文本，只要对象。
     *
     * @param text JSON 文本
     * @return 读出的对象；读不了或不是对象时为空
     */
    public static Optional<Map<?, ?>> parseMap(final String text) {
        return parse(text).flatMap(value -> value instanceof Map<?, ?> map ? Optional.of(map) : Optional.empty());
    }

    /**
     * 工具调用入参转成 Map：已是 Map 原样返回，非空文本按 JSON 对象读。
     *
     * @param args 入参（Map 或 JSON 文本）
     * @return 入参 Map；其余情况（含读不了）为空 Map
     */
    public static Map<?, ?> argsMap(final Object args) {
        if (args instanceof Map<?, ?> map) {
            return map;
        }
        return args instanceof String text && !text.isBlank() ? parseMap(text).orElse(Map.of()) : Map.of();
    }

    /**
     * tool_call 载荷的入参原值：core 形态的 {@code arguments} 键在场即取之（JSON 文本或 Map），
     * 否则取 ToolTrackingRail 形态的 {@code tool_args}——双键取值口径的唯一维护点。
     *
     * @param call tool_call 载荷
     * @return 入参原值（两键皆缺为 null）
     */
    public static Object callArguments(final Map<?, ?> call) {
        return call.containsKey("arguments") ? call.get("arguments") : call.get("tool_args");
    }

    /**
     * 写成 JSON 文本。
     *
     * @param value 值
     * @return JSON 文本；写不了时为空
     */
    public static Optional<String> toJson(final Object value) {
        try {
            return Optional.of(MAPPER.writeValueAsString(value));
        } catch (JsonProcessingException ex) {
            return Optional.empty();
        }
    }
}
