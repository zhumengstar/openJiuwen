/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 知识库文档状态渲染契约测试。
 *
 * @since 2026-10-29
 */
class DaDocStatsRendererTest {
    private static final String STALE_WARNING = "此前的知识库查询结果可能已过期";

    @Test
    void render_allMode_usesWholeKnowledgeBaseWording() {
        String output = renderEntry("kb-1", "all", validStats());
        assertThat(output).contains("- 知识库 kb-1（全部文档）：共 2 篇，就绪 1，未就绪 1，失败 0；"
                + "最近变更 2026-10-29T06:39:00.000Z");
    }

    @Test
    void render_idFallback_usesIdWhenKbIdIsAbsent() {
        Map<String, Object> knowledgeBase = new LinkedHashMap<>();
        knowledgeBase.put("id", "kb-legacy");
        knowledgeBase.put("mode", "all");
        knowledgeBase.put("docStats", validStats());
        String output = renderScope(List.of(knowledgeBase));
        assertThat(output).contains("知识库 kb-legacy（全部文档）：共 2 篇");
    }

    @Test
    void render_emptyKbId_doesNotFallbackToId() {
        Map<String, Object> knowledgeBase = new LinkedHashMap<>();
        knowledgeBase.put("kbId", "");
        knowledgeBase.put("id", "kb-other");
        knowledgeBase.put("mode", "all");
        knowledgeBase.put("docStats", validStats());
        String output = renderScope(List.of(knowledgeBase));
        assertThat(output).doesNotContain("知识库 kb-other（全部文档）：共");
    }

    @Test
    void render_selectedMode_usesSelectedScopeWording() {
        String output = renderEntry("kb-1", "selected", validStats());
        assertThat(output).contains("- 知识库 kb-1（当前选定范围）：共 2 篇")
                .doesNotContain("知识库 kb-1（全部文档）");
    }

    @Test
    void render_emptySelectedScope_handlesNullTimestamp() {
        Map<String, Object> stats = validStats();
        stats.put("total", 0);
        stats.put("ready", 0);
        stats.put("notReady", 0);
        stats.put("maxUpdatedAt", null);
        String output = renderEntry("kb-empty", "selected", stats);
        assertThat(output).contains("知识库 kb-empty（当前选定范围）：共 0 篇", "最近变更 无")
                .doesNotContain("null");
    }

    @Test
    void render_firstRound_hasStatusWithoutStaleWarning() {
        String output = renderEntry("kb-1", "all", validStats());
        assertThat(output).contains("知识库 kb-1（全部文档）").doesNotContain(STALE_WARNING);
    }

    @Test
    void render_unchanged_hasStatusWithoutStaleWarning() {
        Map<String, Object> change = change(false);
        change.put("previousCapturedAt", "2026-10-29T06:20:00.000Z");
        change.put("netCountDelta", 0);
        String output = renderEntry("kb-1", "all", stats(change));
        assertThat(output).contains("知识库 kb-1（全部文档）").doesNotContain(STALE_WARNING);
    }

    @Test
    void render_reasonlessChange_suppressesStaleWarning() {
        Map<String, Object> change = change(false);
        change.put("changed", true);
        change.put("previousCapturedAt", "2026-10-29T06:20:00.000Z");
        change.put("netCountDelta", 0);
        String output = renderEntry("kb-1", "all", stats(change));
        assertThat(output).contains("知识库 kb-1（全部文档）")
                .doesNotContain(STALE_WARNING, "当前知识库范围有变化：；");
    }

    @Test
    void render_changed_includesCompleteWarningAndDetail() {
        String output = renderEntry("kb-1", "all", stats(change(true)));
        assertThat(output).contains("- 自上一轮以来当前知识库范围有变化：1 篇文档新增或更新，文档总数净增 1；"
                + STALE_WARNING + "，涉及知识库内容时请重新查询。")
                .contains("doc-1", "示例文档.md", "ready", "2026-10-29T06:39:00.000Z");
    }

    @Test
    void render_negativeNetDelta_usesNetDecreaseWording() {
        Map<String, Object> change = change(true);
        change.put("netCountDelta", -2);
        String output = renderEntry("kb-1", "all", stats(change));
        assertThat(output).contains("文档总数净减少 2").doesNotContain("净增", "净减少 -2");
    }

    @Test
    void render_minimumNetDelta_usesPositiveMagnitude() {
        Map<String, Object> change = change(true);
        change.put("netCountDelta", Integer.MIN_VALUE);
        String output = renderEntry("kb-1", "all", stats(change));
        assertThat(output).contains("文档总数净减少 2147483648")
                .doesNotContain("文档总数净减少 -2147483648");
    }

    @Test
    void render_zeroNetDelta_omitsCountChange() {
        Map<String, Object> change = change(true);
        change.put("netCountDelta", 0);
        String output = renderEntry("kb-1", "all", stats(change));
        assertThat(output).contains(STALE_WARNING).doesNotContain("文档总数净增", "文档总数净减少");
    }

    @Test
    void render_selectionChanged_includesSelectionWarning() {
        Map<String, Object> change = change(true);
        change.put("selectionChanged", true);
        String output = renderEntry("kb-1", "selected", stats(change));
        assertThat(output).contains("知识库选择范围也有变化", STALE_WARNING);
    }

    @Test
    void render_truncatedChange_listsOnlyTwentyDocuments() {
        Map<String, Object> change = change(true);
        change.put("updatedCount", 25);
        change.put("updatedDocuments", documents(25));
        change.put("truncated", true);
        String output = renderEntry("kb-1", "all", stats(change));
        assertThat(output).contains("doc-20", "仅列出前 20 条变化明细")
                .doesNotContain("doc-21", "doc-25");
        assertThat(output.split("doc-", -1)).hasSize(21);
    }

    @Test
    void render_unmarkedLocalTruncation_ignoresStats() {
        Map<String, Object> change = change(true);
        change.put("updatedCount", 25);
        change.put("updatedDocuments", documents(25));
        change.put("truncated", false);
        String output = renderEntry("kb-1", "all", stats(change));
        assertThat(output).doesNotContain("知识库 kb-1（全部文档）：共");
    }

    @Test
    void render_inconsistentTruncationFlag_ignoresStats() {
        Map<String, Object> change = change(true);
        change.put("truncated", true);
        String output = renderEntry("kb-1", "all", stats(change));
        assertThat(output).doesNotContain("知识库 kb-1（全部文档）：共");
    }

    @Test
    void render_multipleKnowledgeBases_rendersEachScope() {
        List<Map<String, Object>> bases = List.of(knowledgeBase("kb-1", "all", validStats()),
                knowledgeBase("kb-2", "selected", validStats()));
        String output = renderScope(bases);
        assertThat(output).contains("知识库 kb-1（全部文档）", "知识库 kb-2（当前选定范围）");
    }

    @Test
    void render_kbIdsForm_takesPrecedenceOverKnowledgeBaseStats() {
        Map<String, Object> scope = Map.of("kbIds", List.of("kb-a"), "knowledgeBases",
                List.of(knowledgeBase("kb-b", "all", validStats())));
        DaRunRequest body = new DaRunRequest("session-stats", "问题", null, null, null, scope, null);
        String output = new DaRunParamMapper().sessionContextNote(body);
        assertThat(output).contains("本会话已选知识库 kbId：kb-a")
                .doesNotContain("知识库 kb-b（全部文档）：共");
    }

    @Test
    void render_emptyKbIdsForm_suppressesKnowledgeBaseStats() {
        Map<String, Object> scope = Map.of("kbIds", List.of(), "knowledgeBases",
                List.of(knowledgeBase("kb-b", "all", validStats())));
        DaRunRequest body = new DaRunRequest("session-stats", "问题", null, null, null, scope, null);
        String output = new DaRunParamMapper().sessionContextNote(body);
        assertThat(output).contains("本会话未选知识库").doesNotContain("知识库 kb-b（全部文档）：共");
    }

    @Test
    void render_filenameWithLineBreaks_keepsDetailOnOneLine() {
        Map<String, Object> change = change(true);
        change.put("updatedDocuments", List.of(document(1, "报告\r\n终稿.md")));
        String output = renderEntry("kb-1", "all", stats(change));
        assertThat(output).contains("报告  终稿.md").doesNotContain("报告\r\n终稿.md");
    }

    @Test
    void render_unknownVersion_ignoresStats() {
        Map<String, Object> stats = validStats();
        stats.put("version", 2);
        assertThat(renderEntry("kb-1", "all", stats)).doesNotContain("知识库 kb-1（全部文档）：共");
    }

    @Test
    void render_missingRequiredField_ignoresStats() {
        Map<String, Object> stats = validStats();
        stats.remove("ready");
        assertThat(renderEntry("kb-1", "all", stats)).doesNotContain("知识库 kb-1（全部文档）：共");
    }

    @Test
    void render_wrongFieldType_ignoresStats() {
        Map<String, Object> stats = validStats();
        stats.put("total", "2");
        assertThat(renderEntry("kb-1", "all", stats)).doesNotContain("知识库 kb-1（全部文档）：共");
    }

    @Test
    void render_wrongDocStatsType_ignoresStats() {
        assertThat(renderEntry("kb-1", "all", "invalid")).doesNotContain("知识库 kb-1（全部文档）：共");
    }

    @Test
    void render_malformedChangeDetail_ignoresStats() {
        Map<String, Object> change = change(true);
        change.put("updatedDocuments", List.of("invalid"));
        String output = renderEntry("kb-1", "all", stats(change));
        assertThat(output).doesNotContain("知识库 kb-1（全部文档）：共", STALE_WARNING);
    }

    @Test
    void render_invalidEntry_doesNotSuppressValidEntry() {
        List<Map<String, Object>> bases = List.of(knowledgeBase("kb-bad", "all", "invalid"),
                knowledgeBase("kb-good", "selected", validStats()));
        String output = renderScope(bases);
        assertThat(output).contains("知识库 kb-good（当前选定范围）：共 2 篇")
                .doesNotContain("知识库 kb-bad（全部文档）：共");
    }

    private static Map<String, Object> validStats() {
        return stats(change(false));
    }

    private static Map<String, Object> stats(Map<String, Object> change) {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("version", 1);
        stats.put("total", 2);
        stats.put("ready", 1);
        stats.put("notReady", 1);
        stats.put("error", 0);
        stats.put("maxUpdatedAt", "2026-10-29T06:39:00.000Z");
        stats.put("capturedAt", "2026-10-29T06:40:00.000Z");
        stats.put("change", change);
        return stats;
    }

    private static Map<String, Object> change(boolean changed) {
        Map<String, Object> change = new LinkedHashMap<>();
        change.put("previousCapturedAt", changed ? "2026-10-29T06:20:00.000Z" : null);
        change.put("changed", changed);
        change.put("selectionChanged", false);
        change.put("updatedCount", changed ? 1 : 0);
        change.put("netCountDelta", changed ? 1 : null);
        change.put("updatedDocuments", changed ? List.of(document(1, "示例文档.md")) : List.of());
        change.put("truncated", false);
        return change;
    }

    private static List<Map<String, Object>> documents(int count) {
        List<Map<String, Object>> documents = new ArrayList<>();
        for (int index = 1; index <= count; index++) {
            documents.add(document(index, "文档-" + index + ".md"));
        }
        return documents;
    }

    private static Map<String, Object> document(int index, String filename) {
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("docId", "doc-" + index);
        document.put("filename", filename);
        document.put("status", "ready");
        document.put("updatedAt", "2026-10-29T06:39:00.000Z");
        return document;
    }

    private static String renderEntry(String kbId, String mode, Object stats) {
        return renderScope(List.of(knowledgeBase(kbId, mode, stats)));
    }

    private static Map<String, Object> knowledgeBase(String kbId, String mode, Object stats) {
        Map<String, Object> knowledgeBase = new LinkedHashMap<>();
        knowledgeBase.put("kbId", kbId);
        knowledgeBase.put("mode", mode);
        knowledgeBase.put("docStats", stats);
        return knowledgeBase;
    }

    private static String renderScope(List<Map<String, Object>> knowledgeBases) {
        Map<String, Object> scope = Map.of("knowledgeBases", knowledgeBases);
        DaRunRequest body = new DaRunRequest("session-stats", "问题", null, null, null, scope, null);
        return new DaRunParamMapper().sessionContextNote(body);
    }
}
