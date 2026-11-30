/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.hosted.research;

import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Agent A owns financial analysis; Agent B owns retrieval. Tools never call the other agent directly.
 *
 * @since 0.1.1
 */
public final class ResearchTools {
    private static final Logger LOG = LoggerFactory.getLogger(ResearchTools.class);
    private static final List<String> PRODUCTS = List.of("postgresql", "opensearch", "redis");

    private ResearchTools() {
    }

    /**
     * Build the financial analysis tools for Agent A.
     *
     * @return configured local tools
     */
    public static List<Object> analystTools() {
        Map<String, Object> option = objectSchema(
                Map.of("product", Map.of("type", "string", "enum", PRODUCTS), "monthly_infrastructure",
                        moneySchema("每月基础设施费用，人民币元"), "monthly_operations",
                        moneySchema("每月运维费用，人民币元"),
                        "one_time_migration", moneySchema("一次性迁移费用，人民币元")),
                List.of("product", "monthly_infrastructure", "monthly_operations", "one_time_migration"));
        return List.of(
                tool("research_a_tco", "calculate_tco",
                        "计算 Agent B 返回的方案规划成本。一次传入全部候选方案，返回按总成本排序的明细；"
                                + "这些费用是演示预算，不是厂商报价。",
                        objectSchema(
                                Map.of("months",
                                        Map.of("type", "integer", "minimum", 1, "maximum", 120, "description",
                                                "用户明确确认的评估周期月数；缺失时必须先追问，不允许默认值"),
                                        "monthly_budget", moneySchema("可选：用户指定的每月预算上限"), "options",
                                        Map.of("type", "array", "minItems", 1, "maxItems", 3, "items", option)),
                                List.of("months", "options")),
                        ResearchTools::calculateTco));
    }

    /**
     * Build retrieval tools backed by the packaged knowledge base.
     *
     * @param knowledgeBase source repository
     * @return configured local tools
     */
    public static List<Object> evidenceTools(ResearchKnowledgeBase knowledgeBase) {
        return List.of(tool("research_b_search", "search_sources",
                "检索随 JAR 打包的知识库检索技术资料。支持 PostgreSQL、OpenSearch、Redis；"
                        + "query 可用‘知识库 检索’查询全部。返回来源ID和摘要，"
                        + "需再用 read_source 获取事实、限制和演示预算。不是实时互联网搜索。",
                objectSchema(
                        Map.of("query", Map.of("type", "string", "minLength", 1, "maxLength", 2000), "product",
                                Map.of("type", "string", "enum", List.of("all", "postgresql", "opensearch", "redis"))),
                        List.of("query", "product")),
                input -> {
                    String query = text(input, "query");
                    String product = text(input, "product");
                    if (!"all".equals(product) && !PRODUCTS.contains(product)) {
                        throw new IllegalArgumentException("Unsupported product: " + product);
                    }
                    var results = knowledgeBase.search(query, product);
                    LOG.info("research-tool agent=agent-b tool=search_sources product={} results={}", product,
                            results.size());
                    return Map.of("mode", "packaged_sources", "results", results);
                }),
                tool("research_b_read", "read_source",
                        "按 search_sources 返回的 source_id 读取完整资料，"
                                + "包括官方文档摘要、适用范围、限制和内部演示成本假设。",
                        objectSchema(Map.of("source_id", Map.of("type", "string", "minLength", 1)),
                                List.of("source_id")),
                        input -> {
                            var source = knowledgeBase.read(text(input, "source_id"));
                            LOG.info("research-tool agent=agent-b tool=read_source sourceId={}", source.id());
                            return source;
                        }));
    }

    private static Object calculateTco(Map<String, Object> input) {
        int months = new BigDecimal(String.valueOf(input.get("months"))).intValueExact();
        if (months < 1 || months > 120) {
            throw new IllegalArgumentException("months must be between 1 and 120");
        }
        if (!(input.get("options") instanceof List<?> options) || options.isEmpty() || options.size() > 3) {
            throw new IllegalArgumentException("options must contain 1 to 3 products");
        }
        BigDecimal budget = input.containsKey("monthly_budget") ? money(input, "monthly_budget") : null;
        List<Map<String, Object>> results = new ArrayList<>();
        for (Object value : options) {
            if (!(value instanceof Map<?, ?> values)) {
                throw new IllegalArgumentException("Each option must be an object");
            }
            String product = text(values, "product");
            if (!PRODUCTS.contains(product)
                    || results.stream().anyMatch(result -> product.equals(result.get("product")))) {
                throw new IllegalArgumentException("Unsupported or duplicate product: " + product);
            }
            BigDecimal infrastructure = money(values, "monthly_infrastructure");
            BigDecimal operations = money(values, "monthly_operations");
            BigDecimal migration = money(values, "one_time_migration");
            BigDecimal monthly = infrastructure.add(operations);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("product", product);
            row.put("monthly_infrastructure", infrastructure);
            row.put("monthly_operations", operations);
            row.put("monthly_recurring", monthly);
            row.put("one_time_migration", migration);
            row.put("total_cost", monthly.multiply(BigDecimal.valueOf(months)).add(migration));
            if (budget != null) {
                row.put("within_monthly_budget", monthly.compareTo(budget) <= 0);
            }
            results.add(row);
        }
        results.sort(Comparator.comparing(ResearchTools::totalCost));
        LOG.info("research-tool agent=agent-a tool=calculate_tco months={} options={}", months, results.size());
        return Map.of("currency", "CNY", "cost_basis", "illustrative_internal_planning_estimate", "months", months,
                "formula", "(monthly_infrastructure + monthly_operations) * months + one_time_migration", "options",
                results);
    }

    private static BigDecimal totalCost(Map<String, Object> row) {
        Object value = row.get("total_cost");
        if (value instanceof BigDecimal amount) {
            return amount;
        }
        throw new IllegalStateException("total_cost must be a decimal number");
    }

    private static LocalFunction tool(String id, String name, String description, Map<String, Object> schema,
            Function<Map<String, Object>, Object> function) {
        return new LocalFunction(
                ToolCard.builder().id(id).name(name).description(description).inputParams(schema).build(), input -> {
                    try {
                        return function.apply(input);
                    } catch (IllegalArgumentException | ArithmeticException exception) {
                        return Map.of("error", exception.getMessage(), "tool", name);
                    }
                });
    }

    private static Map<String, Object> objectSchema(Map<String, Object> properties, List<String> required) {
        return Map.of("type", "object", "properties", properties, "required", required, "additionalProperties", false);
    }

    private static Map<String, Object> moneySchema(String description) {
        return Map.of("type", "number", "minimum", 0, "maximum", 1_000_000_000, "description", description);
    }

    private static BigDecimal money(Map<?, ?> input, String key) {
        BigDecimal value = new BigDecimal(String.valueOf(input.get(key)));
        if (value.signum() < 0 || value.compareTo(BigDecimal.valueOf(1_000_000_000)) > 0) {
            throw new IllegalArgumentException(key + " must be between 0 and 1000000000");
        }
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    private static String text(Map<?, ?> input, String key) {
        if (!(input.get(key) instanceof String value) || value.isBlank()) {
            throw new IllegalArgumentException(key + " must be a non-blank string");
        }
        return value.trim();
    }
}
