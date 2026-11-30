/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.compact;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;

/**
 * Fixed fictional products shared by historical fixtures and live read-only tools.
 *
 * @since 2026-10-16
 */
final class ProductCatalog {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final Logger LOG = LoggerFactory.getLogger(ProductCatalog.class);

    private final JsonNode catalog;

    ProductCatalog() throws IOException {
        try (InputStream input = ProductCatalog.class.getResourceAsStream("/shopping/catalog.json")) {
            if (input == null) {
                throw new IOException("missing shopping/catalog.json");
            }
            catalog = JSON.readTree(input);
        }
    }

    JsonNode search(String category) {
        if (!"洗衣机".equals(category)) {
            throw new IllegalArgumentException("category must be 洗衣机");
        }
        ObjectNode result = JSON.createObjectNode();
        result.set("notice", catalog.get("notice"));
        ArrayNode products = result.putArray("products");
        catalog.get("products").forEach(product -> products.add(basic(product)));
        return result;
    }

    JsonNode details(String id, String section) {
        if (!List.of("basic", "reviews", "noise", "installation").contains(section)) {
            throw new IllegalArgumentException("unknown product section");
        }
        for (JsonNode product : catalog.get("products")) {
            if (id.equals(product.path("product_id").asText())) {
                ObjectNode result = basic(product);
                result.set(section, product.get(section));
                return result;
            }
        }
        throw new IllegalArgumentException("unknown product_id");
    }

    private ObjectNode basic(JsonNode product) {
        ObjectNode result = JSON.createObjectNode();
        for (String key : List.of("product_id", "name", "price_yuan", "width_cm", "depth_cm", "capacity_kg", "spin_rpm",
                "noise_db")) {
            result.set(key, product.get(key));
        }
        return result;
    }

    List<LocalFunction> tools() {
        ToolCard search = ToolCard.builder().id("shopping-search").name("search_products")
                .description("查询虚拟商品目录，返回全部候选，不按用户条件过滤。").inputParams(Map.of("type", "object", "properties",
                        Map.of("category", Map.of("type", "string")), "required", List.of("category")))
                .build();
        ToolCard details = ToolCard.builder().id("shopping-details").name("get_product_details")
                .description("核对指定商品的最新固定价格、尺寸及指定栏目；section 为 basic/reviews/noise/installation。")
                .inputParams(Map.of("type", "object", "properties",
                        Map.of("product_id", Map.of("type", "string"), "section",
                                Map.of("type", "string", "enum", List.of("basic", "reviews", "noise", "installation"))),
                        "required", List.of("product_id", "section")))
                .build();
        return List.of(
                new LocalFunction(search,
                        inputs -> record("search_products", search(String.valueOf(inputs.get("category"))))),
                new LocalFunction(details, inputs -> record("get_product_details",
                        details(String.valueOf(inputs.get("product_id")), String.valueOf(inputs.get("section"))))));
    }

    private String record(String name, JsonNode result) {
        LOG.info("Tool phase=complete name={} outcome=SUCCESS", name);
        return result.toString();
    }
}
