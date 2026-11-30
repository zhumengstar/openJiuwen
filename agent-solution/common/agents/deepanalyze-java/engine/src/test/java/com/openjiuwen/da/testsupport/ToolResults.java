/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.testsupport;

import com.openjiuwen.harness.tools.ToolOutput;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 测试里取工具结果与嵌套值：先 instanceof，类型不符直接抛 AssertionError。
 *
 * @since 0.1.3
 */
public final class ToolResults {
    private ToolResults() {
    }

    /**
     * 工具 invoke 的返回值转成 ToolOutput。
     *
     * @param raw 工具 invoke 的返回值
     * @return ToolOutput 信封
     */
    public static ToolOutput output(Object raw) {
        if (raw instanceof ToolOutput output) {
            return output;
        }
        throw new AssertionError("expected ToolOutput but was: " + raw);
    }

    /**
     * 成功结果的 data（Map 形态）。
     *
     * @param raw 工具 invoke 的返回值或 ToolOutput
     * @return data 的键值副本
     */
    public static Map<String, Object> data(Object raw) {
        ToolOutput output = output(raw);
        if (output.isSuccess() && output.getData() instanceof Map<?, ?>) {
            return map(output.getData());
        }
        throw new AssertionError("expected successful map data but was: " + output.getData()
                + " error=" + output.getError());
    }

    /**
     * 按 Map 取值，键转成字符串（便于 containsEntry 断言）。
     *
     * @param value 待取的值
     * @return 键值副本
     */
    public static Map<String, Object> map(Object value) {
        if (value instanceof Map<?, ?> source) {
            Map<String, Object> copy = new LinkedHashMap<>();
            source.forEach((key, item) -> copy.put(String.valueOf(key), item));
            return copy;
        }
        throw new AssertionError("expected a map but was: " + value);
    }

    /**
     * 按 List 取值。
     *
     * @param value 待取的值
     * @return 列表
     */
    public static List<?> list(Object value) {
        if (value instanceof List<?> items) {
            return items;
        }
        throw new AssertionError("expected a list but was: " + value);
    }
}
