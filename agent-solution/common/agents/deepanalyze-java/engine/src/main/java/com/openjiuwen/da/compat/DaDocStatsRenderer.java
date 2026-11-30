/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;

/**
 * 将知识库文档统计与变化信息安全渲染到会话信息中。
 *
 * @since 2026-10-29
 */
final class DaDocStatsRenderer {
    private static final int SUPPORTED_VERSION = 1;
    private static final int MAX_DOCUMENT_DETAILS = 20;
    private static final String STALE_WARNING = "此前的知识库查询结果可能已过期，涉及知识库内容时请重新查询。";

    private DaDocStatsRenderer() {
    }

    static String render(Map<String, Object> scope) {
        if (scope == null || scope.get("kbIds") instanceof List<?>) {
            return "";
        }
        if (!(scope.get("knowledgeBases") instanceof List<?> knowledgeBases)) {
            return "";
        }
        StringBuilder output = new StringBuilder();
        for (Object knowledgeBase : knowledgeBases) {
            if (knowledgeBase instanceof Map<?, ?> entry) {
                output.append(renderEntry(entry));
            }
        }
        return output.toString();
    }

    private static String renderEntry(Map<?, ?> knowledgeBase) {
        String kbId = knowledgeBaseId(knowledgeBase);
        if (kbId.isEmpty()
                || !(knowledgeBase.get("mode") instanceof String mode)
                || !("all".equals(mode) || "selected".equals(mode))
                || !(knowledgeBase.get("docStats") instanceof Map<?, ?> stats)
                || !isValidStats(stats)) {
            return "";
        }
        StringBuilder output = new StringBuilder(renderStatus(kbId, mode, stats));
        Map<?, ?> change = stats.get("change") instanceof Map<?, ?> value ? value : Map.of();
        output.append(renderChange(change));
        return output.toString();
    }

    private static String knowledgeBaseId(Map<?, ?> knowledgeBase) {
        Object candidate = knowledgeBase.get("kbId") instanceof String kbId ? kbId : knowledgeBase.get("id");
        return candidate instanceof String kbId && !kbId.isEmpty() ? kbId : "";
    }

    private static String renderStatus(String kbId, String mode, Map<?, ?> stats) {
        String scopeLabel = "all".equals(mode) ? "全部文档" : "当前选定范围";
        String maxUpdatedAt = stats.get("maxUpdatedAt") instanceof String value ? value : "无";
        return "\n- 知识库 " + kbId + "（" + scopeLabel + "）：共 " + intValue(stats, "total") + " 篇，就绪 "
                + intValue(stats, "ready") + "，未就绪 " + intValue(stats, "notReady") + "，失败 "
                + intValue(stats, "error") + "；最近变更 " + maxUpdatedAt;
    }

    private static String renderChange(Map<?, ?> change) {
        if (!Boolean.TRUE.equals(change.get("changed"))) {
            return "";
        }
        String summary = changeSummary(change);
        if (summary.isEmpty()) {
            return "";
        }
        StringBuilder output = new StringBuilder("\n- 自上一轮以来当前知识库范围有变化：");
        output.append(summary).append("；").append(STALE_WARNING);
        appendDocumentDetails(output, change);
        if (Boolean.TRUE.equals(change.get("truncated"))) {
            output.append("\n  - 仅列出前 20 条变化明细。");
        }
        return output.toString();
    }

    private static String changeSummary(Map<?, ?> change) {
        List<String> parts = new ArrayList<>();
        int updatedCount = intValue(change, "updatedCount");
        if (updatedCount > 0) {
            parts.add(updatedCount + " 篇文档新增或更新");
        }
        OptionalInt netCountDelta = integer(change.get("netCountDelta"));
        if (netCountDelta.isPresent() && netCountDelta.getAsInt() != 0) {
            int delta = netCountDelta.getAsInt();
            parts.add(delta > 0 ? "文档总数净增 " + delta : "文档总数净减少 " + Math.abs((long) delta));
        }
        if (Boolean.TRUE.equals(change.get("selectionChanged"))) {
            parts.add("知识库选择范围也有变化");
        }
        return String.join("，", parts);
    }

    private static void appendDocumentDetails(StringBuilder output, Map<?, ?> change) {
        if (!(change.get("updatedDocuments") instanceof List<?> documents)) {
            return;
        }
        int detailCount = Math.min(documents.size(), MAX_DOCUMENT_DETAILS);
        for (int index = 0; index < detailCount; index++) {
            if (!(documents.get(index) instanceof Map<?, ?> document)) {
                return;
            }
            String filename = String.valueOf(document.get("filename")).replace('\r', ' ').replace('\n', ' ');
            output.append("\n  - ").append(document.get("docId")).append("：").append(filename)
                    .append("（状态 ").append(document.get("status")).append("，更新于 ")
                    .append(document.get("updatedAt")).append("）");
        }
    }

    private static boolean isValidStats(Map<?, ?> stats) {
        OptionalInt version = integer(stats.get("version"));
        OptionalInt total = integer(stats.get("total"));
        OptionalInt ready = integer(stats.get("ready"));
        OptionalInt notReady = integer(stats.get("notReady"));
        OptionalInt error = integer(stats.get("error"));
        if (version.isEmpty() || version.getAsInt() != SUPPORTED_VERSION
                || !areValidCounts(total, ready, notReady, error)) {
            return false;
        }
        boolean timestampsValid = stats.containsKey("maxUpdatedAt")
                && isStringOrNull(stats.get("maxUpdatedAt")) && stats.get("capturedAt") instanceof String;
        return timestampsValid && stats.get("change") instanceof Map<?, ?> change && isValidChange(change);
    }

    private static boolean areValidCounts(OptionalInt total, OptionalInt ready, OptionalInt notReady,
            OptionalInt error) {
        if (total.isEmpty() || ready.isEmpty() || notReady.isEmpty() || error.isEmpty()) {
            return false;
        }
        if (total.getAsInt() < 0 || ready.getAsInt() < 0 || notReady.getAsInt() < 0 || error.getAsInt() < 0) {
            return false;
        }
        long countSum = (long) ready.getAsInt() + notReady.getAsInt() + error.getAsInt();
        return total.getAsInt() == countSum;
    }

    private static boolean isValidChange(Map<?, ?> change) {
        boolean nullableFieldsValid = change.containsKey("previousCapturedAt")
                && isStringOrNull(change.get("previousCapturedAt")) && change.containsKey("netCountDelta")
                && (change.get("netCountDelta") == null || integer(change.get("netCountDelta")).isPresent());
        OptionalInt updatedCount = integer(change.get("updatedCount"));
        return nullableFieldsValid && change.get("changed") instanceof Boolean
                && change.get("selectionChanged") instanceof Boolean && change.get("truncated") instanceof Boolean
                && updatedCount.isPresent() && updatedCount.getAsInt() >= 0
                && change.get("updatedDocuments") instanceof List<?> documents
                && isValidChangeDetails(change, updatedCount.getAsInt(), documents);
    }

    private static boolean isValidChangeDetails(Map<?, ?> change, int updatedCount, List<?> documents) {
        return areValidDocuments(documents) && hasConsistentTruncation(change, updatedCount, documents);
    }

    private static boolean hasConsistentTruncation(Map<?, ?> change, int updatedCount, List<?> documents) {
        boolean expected = updatedCount > Math.min(documents.size(), MAX_DOCUMENT_DETAILS);
        return Boolean.valueOf(expected).equals(change.get("truncated"));
    }

    private static boolean areValidDocuments(List<?> documents) {
        int detailCount = Math.min(documents.size(), MAX_DOCUMENT_DETAILS);
        for (int index = 0; index < detailCount; index++) {
            if (!(documents.get(index) instanceof Map<?, ?> document)
                    || !(document.get("docId") instanceof String)
                    || !(document.get("filename") instanceof String)
                    || !(document.get("status") instanceof String)
                    || !(document.get("updatedAt") instanceof String)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isStringOrNull(Object value) {
        return value == null || value instanceof String;
    }

    private static int intValue(Map<?, ?> values, String key) {
        return integer(values.get(key)).orElseThrow();
    }

    private static OptionalInt integer(Object value) {
        if (!(value instanceof Number number) || !(value instanceof Integer || value instanceof Long)) {
            return OptionalInt.empty();
        }
        long longValue = number.longValue();
        if (longValue < Integer.MIN_VALUE || longValue > Integer.MAX_VALUE) {
            return OptionalInt.empty();
        }
        return OptionalInt.of(number.intValue());
    }
}
