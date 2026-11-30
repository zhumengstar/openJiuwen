/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.dd;

import com.openjiuwen.framework.citation.CitationRecord;
import com.openjiuwen.framework.citation.CitationSource;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DdSourceFieldsFetcher 红绿测试 —— sessionId → Web 检索来源 → 章号分组，
 * 输入节点值形态「N 条来源：名称1；名称2…」（计数前置，40 字符截断窗内仍可读）。
 * 章节归属口径：sectionId 章号匹配=该章来源；sectionId 空/无法解析=会话共享检索池。
 * §11#7（2026-09-19）：有本章来源时 headline=本章实际条数、共享池改为「另有 N 条」
 * 附注披露（不再把池并入总数虚报章级来源量）；tagged==0 保留池披露原文案。
 * resolver 注入缝隔离静态存储。
 */
class DdSourceFieldsFetcherTest {
    private static final List<CitationRecord> RECORDS = List.of(
            web("5.1", "A站"),
            web("5.4", "A站"),
            web("5.2", "B站"),
            web("6.1", "C站"),
            web("6.3", "C站"),
            web(null, "无归属来源"),
            web("ch7", "示例市政府官网"));

    private static CitationRecord web(String sectionId, String sourceName) {
        return new CitationRecord("web:" + sectionId + ":" + sourceName, CitationSource.WEB,
                sourceName, null, null, null, sectionId, "摘要片段", "https://example.com/x", Map.of());
    }
    private static Function<String, List<CitationRecord>> okResolver() {
        return sid -> RECORDS;
    }

    @Test
    void groupsByChapterWithDedupedNamesAndCount() {
        DdSourceFieldsFetcher f = new DdSourceFieldsFetcher("sess1", okResolver());
        Map<String, String> out = f.fetchFields("sess1", "ch5");
        // §11#7：headline=本章实际 3 条（名称只列本章），池 1 条改「另有」附注披露
        assertEquals(1, out.size());
        assertEquals("3 条本章来源（另有 1 条会话共享池，未分章）：A站；B站", out.get("5"));
    }

    @Test
    void chapterKeyFromChPrefixSectionId() {
        DdSourceFieldsFetcher f = new DdSourceFieldsFetcher("sess1", okResolver());
        Map<String, String> out = f.fetchFields("sess1", "ch7");
        assertEquals("1 条本章来源（另有 1 条会话共享池，未分章）：示例市政府官网", out.get("7"));
    }

    @Test
    void duplicateNamesCountedPerRecordNotPerName() {
        DdSourceFieldsFetcher f = new DdSourceFieldsFetcher("sess1", okResolver());
        Map<String, String> out = f.fetchFields("sess1", "ch6");
        assertEquals("2 条本章来源（另有 1 条会话共享池，未分章）：C站", out.get("6"));
    }

    @Test
    void poolOnlyChapterDisclosesSharedPool() {
        DdSourceFieldsFetcher f = new DdSourceFieldsFetcher("sess1", okResolver());
        Map<String, String> out = f.fetchFields("sess1", "ch9");
        // 无任何章 tagged → 仅共享池，文案显式披露未分章归属（不虚报章节精确性）
        assertEquals("1 条来源（会话共享检索池，未分章）：无归属来源", out.get("9"));
    }

    @Test
    void allPoolRecordsStillReturnable() {
        List<CitationRecord> poolOnly = List.of(
                web(null, "A站"), web("", "B站"), web("summary", "C站"));
        DdSourceFieldsFetcher f = new DdSourceFieldsFetcher("sess1", sid -> poolOnly);
        Map<String, String> out = f.fetchFields("sess1", "ch3");
        // null / 空串 / 无法解析（summary）三种 sectionId 全部落池
        assertEquals("3 条来源（会话共享检索池，未分章）：A站；B站；C站", out.get("3"));
    }

    @Test
    void unparseableChapterIdReturnsEmpty() {
        DdSourceFieldsFetcher f = new DdSourceFieldsFetcher("sess1", okResolver());
        assertTrue(f.fetchFields("sess1", "summary").isEmpty());
    }

    @Test
    void blankTicketNoFallsBackToInstanceSession() {
        DdSourceFieldsFetcher f = new DdSourceFieldsFetcher("sess1", okResolver());
        Map<String, String> out = f.fetchFields("", "ch5");
        assertEquals("3 条本章来源（另有 1 条会话共享池，未分章）：A站；B站", out.get("5"));
    }

    @Test
    void resolverFailureDegradesToEmptyNotThrow() {
        DdSourceFieldsFetcher f = new DdSourceFieldsFetcher("sess1",
                sid -> {
                    throw new IllegalStateException("溯源库不可达");
                });
        Map<String, String> out = f.fetchFields("sess1", "ch5");
        assertTrue(out.isEmpty());
    }

    @Test
    void longSourceListTruncatesNamesAtFive() {
        List<CitationRecord> many = List.of(
                web("5.1", "A站"), web("5.1", "B站"), web("5.1", "C站"),
                web("5.2", "D站"), web("5.3", "E站"), web("5.4", "F站"));
        DdSourceFieldsFetcher f = new DdSourceFieldsFetcher("sess1", sid -> many);
        Map<String, String> out = f.fetchFields("sess1", "ch5");
        assertEquals("6 条本章来源：A站；B站；C站；D站；E站 等", out.get("5"));
    }

    @Test
    void fromMockIsFalse() {
        assertFalse(new DdSourceFieldsFetcher("sess1", okResolver()).fromMock());
    }
}
