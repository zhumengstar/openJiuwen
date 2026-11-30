/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.authflow.b;

import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;

import java.util.List;
import java.util.Map;

/**
 * The demo's protected business tools. The marker prefixes in the results are what the
 * verify runner asserts on; authorization happens in {@link ToolAuthzRail} before the
 * function body runs.
 *
 * @since 2026-10-21
 */
final class OrderTools {
    /** Result marker of a successful query. */
    static final String QUERY_MARKER = "ORDER query ok: ";

    /** Result marker of a successful delete. */
    static final String DELETE_MARKER = "ORDER deleted: ";

    private OrderTools() {
    }

    /**
     * Builds the read-only order lookup tool.
     *
     * @return the read-only order lookup tool
     */
    static LocalFunction queryOrder() {
        return new LocalFunction(orderCard("query_order", "Look up an order by id; requires role order:read"),
                inputs -> {
                    String orderId = orderId(inputs);
                    return QUERY_MARKER + orderId + " status=SHIPPED total=299.00";
                });
    }

    /**
     * Builds the destructive order delete tool.
     *
     * @return the destructive order delete tool
     */
    static LocalFunction deleteOrder() {
        return new LocalFunction(orderCard("delete_order", "Delete an order by id; requires role order:delete"),
                inputs -> {
                    String orderId = orderId(inputs);
                    return DELETE_MARKER + orderId;
                });
    }

    private static ToolCard orderCard(String name, String description) {
        return ToolCard.builder()
                .id(name)
                .name(name)
                .description(description)
                .inputParams(Map.of("type", "object", "properties", Map.of("order_id", Map.of("type", "string")),
                        "required", List.of("order_id")))
                .build();
    }

    private static String orderId(Map<String, Object> inputs) {
        Object orderId = inputs.get("order_id");
        return orderId == null || String.valueOf(orderId).isBlank() ? "ORDER-123" : String.valueOf(orderId);
    }
}
