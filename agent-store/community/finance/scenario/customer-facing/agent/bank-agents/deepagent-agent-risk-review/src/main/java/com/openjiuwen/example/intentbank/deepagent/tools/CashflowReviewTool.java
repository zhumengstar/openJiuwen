/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.intentbank.deepagent.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;

import java.io.IOException;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 经营流水下滑场景评估工具（源自 agent-core-java examples/risk_review_cashflow）。
 *
 * <p>供 DeepAgent 通过 harness tool 机制直接调用：按 party_id 读取本地
 * CSV 数据文件（data/demo_flow_analysis.csv）中示例经营性流水的最新批次，
 * 返回固定 JSON 结构（success / total / company_id /
 * operating_cashflow / assessment_summary / history_info / history_params）。
 *
 * @since 0.1.1
 */
public final class CashflowReviewTool extends Tool {
    private static final String TOOL_ID = "cashflow_review";

    private final FlowCsvClient csvClient;

    /**
     * Construct with a local csv client.
     *
     * @param csvClient the local csv data client
     */
    public CashflowReviewTool(FlowCsvClient csvClient) {
        super(buildCard());
        this.csvClient = csvClient;
    }

    private static ToolCard buildCard() {
        Map<String, Object> partyId = new LinkedHashMap<>();
        partyId.put("type", "string");
        partyId.put("description", "必填，客户号（对应示例流水表 CUST_ID）");

        Map<String, Object> companyId = new LinkedHashMap<>();
        companyId.put("type", "string");
        companyId.put("description", "企业ID");

        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("party_id", partyId);
        properties.put("company_id", companyId);

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", List.of("party_id"));

        return ToolCard.builder()
                .id(TOOL_ID)
                .name(TOOL_ID)
                .description("经营流水下滑场景评估：按 party_id 读取本地 CSV 中示例经营性流水"
                        + "（最新 DATA_DT 批次），返回经营性收支金额/笔数及事实摘要。")
                .inputParams(schema)
                .build();
    }

    @Override
    public Object invoke(Map<String, Object> inputs, Map<String, Object> kwargs) {
        String partyId = asText(inputs, "party_id");

        if (partyId.isBlank()) {
            return errorPayload("party_id required");
        }

        Map<String, String> flow;
        try {
            flow = csvClient.getOperatingFlow(partyId);
        } catch (IOException e) {
            return errorPayload("FLOW_CSV_READ_FAILED: " + e.getMessage());
        }

        String companyId = asText(inputs, "company_id");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("success", true);
        payload.put("total", flow.isEmpty() ? 0 : 1);
        payload.put("company_id", companyId);
        payload.put("operating_cashflow", flow);
        payload.put("assessment_summary", buildSummary(flow));
        payload.put("history_info", Collections.emptyList());
        payload.put("history_params", Collections.emptyMap());
        return payload;
    }

    @Override
    public Iterator<Object> stream(Map<String, Object> inputs, Map<String, Object> kwargs) {
        return List.of((Object) invoke(inputs, kwargs)).iterator();
    }

    private static String buildSummary(Map<String, String> flow) {
        if (flow.isEmpty()) {
            return "未取到示例经营流水分析数据";
        }
        return "已取到示例经营性流水分析（批量日 " + orDash(flow.get("DATA_DT")) + "）："
                + "收入金额=" + orDash(flow.get("INCOME_AMT")) + "，"
                + "收入笔数=" + orDash(flow.get("INCOME_TXN_CNT")) + "，"
                + "支出金额=" + orDash(flow.get("EXPENSE_AMT")) + "，"
                + "支出笔数=" + orDash(flow.get("EXPENSE_TXN_CNT"));
    }

    private static Map<String, Object> errorPayload(String message) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("success", false);
        payload.put("total", 0);
        payload.put("mcp_error", message);
        return payload;
    }

    private static String asText(Map<String, Object> inputs, String key) {
        Object value = inputs == null ? null : inputs.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String orDash(String value) {
        return (value == null || value.isBlank()) ? "-" : value;
    }
}
