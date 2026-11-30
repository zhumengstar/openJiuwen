/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 测试取值：把 Object 按期望类型取出，类型不符直接抛 AssertionError。
 */
final class JsonValues {
    private JsonValues() {
    }

    // 键须为字符串；复制成新 Map，便于按字符串键断言
    static Map<String, Object> map(final Object value) {
        Map<String, Object> copy = new LinkedHashMap<>();
        asMap(value).forEach((key, item) -> copy.put(asText(key), item));
        return copy;
    }

    static Map<?, ?> asMap(final Object value) {
        if (value instanceof Map<?, ?> map) {
            return map;
        }
        throw new AssertionError("expected a Map but was " + value);
    }

    static List<?> asList(final Object value) {
        if (value instanceof List<?> list) {
            return list;
        }
        throw new AssertionError("expected a List but was " + value);
    }

    static String asText(final Object value) {
        if (value instanceof String text) {
            return text;
        }
        throw new AssertionError("expected a String but was " + value);
    }
}
