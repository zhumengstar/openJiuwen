/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.explainability;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 栏位拉取降级诚实标注（Tier-2，2026-09-21 第二票实测事故锁）。
 *
 * <p>explainability 逐章拉取工单栏位曾 `catch (Exception ignored)` 零日志——DB 瞬时故障时
 * 章栏位无声缺失（fieldCount=8 仅 ch9），9.3 completeness 拿残缺输入「如实」报缺失=瞬态假红，
 * 重拉才恢复且无从诊断。修复=失败留 WARN + 图上「拉取失败章」诚实标注（区分「拉取失败」与
 * 「栏位真缺失」）。本测试锁标注形状（前端泛渲染 code/label/desc/fields）。</p>
 */
class ExplainabilityDegradedFetchTest {
    @Test
    void degradedNoteCarriesChaptersAndAntiFalseRedGuidance() {
        Map<String, Object> note = ExplainabilityController.degradedFetchNote(List.of("ch1", "ch6"));
        assertEquals("field_fetch_degraded", note.get("code"));
        assertInstanceOf(String.class, note.get("label"));
        String desc = String.valueOf(note.get("desc"));
        assertTrue(desc.contains("2 章"), "desc 须报失败章数: " + desc);
        assertTrue(desc.contains("重拉"), "desc 须给处置指引（重拉核验），假红勿作实锤: " + desc);
        assertEquals(List.of("ch1", "ch6"), note.get("fields"), "fields 透出失败章号供前端括号列举");
    }

    @Test
    void singleChapterCountReadsNaturally() {
        String desc = String.valueOf(ExplainabilityController.degradedFetchNote(List.of("ch4")).get("desc"));
        assertTrue(desc.contains("1 章"), desc);
    }
}
