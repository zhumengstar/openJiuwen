/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.intentbank.deepagent.tools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 本地 CSV 数据访问客户端（源自 agent-core-java examples/risk_review_cashflow）。
 *
 * <p>从 {@code data/demo_flow_analysis.csv} 读取示例经营性流水数据：
 * 按 CUST_ID 过滤，取 DATA_DT 最新一行，与示例 SQL 语义一致。
 *
 * @since 0.1.1
 */
public final class FlowCsvClient {
    /** 经营性流水返回字段。 */
    private static final String[] OPERATING_FLOW_FIELDS = {
            "CUST_ID", "DATA_DT", "INCOME_AMT", "INCOME_TXN_CNT", "EXPENSE_AMT", "EXPENSE_TXN_CNT"
    };

    private final Path csvFile;

    /**
     * Construct with the csv file path.
     *
     * @param csvFile 示例经营性流水 CSV 文件路径（UTF-8，首行表头）
     */
    public FlowCsvClient(Path csvFile) {
        this.csvFile = csvFile;
    }

    /**
     * 按 party_id（CUST_ID 主键）查询示例经营性流水，取 DATA_DT 最新一行。
     *
     * @param partyId the customer id (CUST_ID)
     * @return 最新一行字段映射；无数据时返回空 Map
     * @throws IOException if csv file access fails
     */
    public Map<String, String> getOperatingFlow(String partyId) throws IOException {
        List<String> lines = Files.readAllLines(csvFile, StandardCharsets.UTF_8);
        if (lines.isEmpty()) {
            return Collections.emptyMap();
        }
        List<String> header = parseCsvLine(lines.get(0));
        Map<String, String> latest = null;
        String latestDataDt = "";
        for (int i = 1; i < lines.size(); i++) {
            List<String> cells = parseCsvLine(lines.get(i));
            Map<String, String> row = toRow(header, cells);
            if (!partyId.equals(row.get("CUST_ID"))) {
                continue;
            }
            String dataDt = row.getOrDefault("DATA_DT", "");
            if (latest == null || dataDt.compareTo(latestDataDt) > 0) {
                latest = row;
                latestDataDt = dataDt;
            }
        }
        return latest == null ? Collections.emptyMap() : pickFlowFields(latest);
    }

    private static Map<String, String> toRow(List<String> header, List<String> cells) {
        Map<String, String> row = new LinkedHashMap<>();
        for (int i = 0; i < header.size(); i++) {
            row.put(header.get(i), i < cells.size() ? cells.get(i) : "");
        }
        return row;
    }

    private static Map<String, String> pickFlowFields(Map<String, String> row) {
        Map<String, String> flow = new LinkedHashMap<>();
        for (String field : OPERATING_FLOW_FIELDS) {
            flow.put(field, row.getOrDefault(field, ""));
        }
        return flow;
    }

    /**
     * 解析一行 CSV：支持双引号包裹与转义（""），与 RFC 4180 语义一致。
     *
     * @param line 原始行
     * @return 单元格列表
     */
    private static List<String> parseCsvLine(String line) {
        List<String> cells = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int index = 0;
        while (index < line.length()) {
            char ch = line.charAt(index);
            if (ch == '"') {
                index = consumeQuoted(line, index, current) + 1;
            } else if (ch == ',') {
                cells.add(current.toString());
                current.setLength(0);
                index++;
            } else {
                current.append(ch);
                index++;
            }
        }
        cells.add(current.toString());
        return cells;
    }

    /**
     * 消费一段双引号包裹的内容（含转义 {@code ""}）。
     *
     * @param line    原始行
     * @param start   开引号所在下标
     * @param current 当前单元格缓冲
     * @return 闭引号所在下标；未闭合时返回行尾下标
     */
    private static int consumeQuoted(String line, int start, StringBuilder current) {
        int index = start + 1;
        while (index < line.length()) {
            char ch = line.charAt(index);
            if (ch != '"') {
                current.append(ch);
                index++;
            } else if (index + 1 < line.length() && line.charAt(index + 1) == '"') {
                current.append('"');
                index += 2;
            } else {
                return index;
            }
        }
        return index;
    }
}
