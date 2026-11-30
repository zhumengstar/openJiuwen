/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 导出报告名与文件名红绿锁（2026-10-10）：
 * {@link OrchestratorController#sanitizeFileName}（纯函数）——报告名是模型/用户给的自由文本，
 * 可能带路径分隔符或通配符（如「2024/2025 年度报告」），直接当文件名会写坏路径或被浏览器拦。
 *
 * <p>文件名、文档标题、Word 页眉三处同源于报告名（`report_subject` → 会话标题 → 场景名），
 * 报告名取值口径的判据锁在 {@code ConversationServiceReportSubjectTest#报告名_*}。
 */
class ExportReportNameTest {
    @Test
    void normalReportName_keptAsIs() {
        assertEquals("示例科技公司尽职调查报告",
            OrchestratorController.sanitizeFileName("示例科技公司尽职调查报告"));
        assertEquals("示例科技公司2025年度尽职调查报告",
            OrchestratorController.sanitizeFileName("示例科技公司2025年度尽职调查报告"));
    }

    @Test
    void illegalChars_replacedWithUnderscore() {
        assertEquals("2024_2025 年度报告", OrchestratorController.sanitizeFileName("2024/2025 年度报告"));
        assertEquals("A_B_C_D_E_F_G_H_I",
            OrchestratorController.sanitizeFileName("A\\B:C*D?E\"F<G>H|I"));
    }

    @Test
    void newlineTab_collapsedToSingleSpace_noUnderscore() {
        assertEquals("示例科技公司 尽调 报告", OrchestratorController.sanitizeFileName("示例科技公司\n\t尽调  报告"));
        assertEquals("示例科技公司 尽调报告", OrchestratorController.sanitizeFileName("示例科技公司\n尽调报告"));
    }

    @Test
    void trailingDotsAndSpaces_removed_notAllowedOnWindows() {
        assertEquals("示例科技公司尽调报告", OrchestratorController.sanitizeFileName("示例科技公司尽调报告...  "));
    }

    @Test
    void tooLong_truncatedTo80Chars() {
        String long80 = "报".repeat(80);
        assertEquals(long80, OrchestratorController.sanitizeFileName("报".repeat(200)));
        assertEquals(80, OrchestratorController.sanitizeFileName("报".repeat(200)).length());
    }

    @Test
    void blankOrAllIllegal_fallsBackToDefault() {
        assertEquals("报告", OrchestratorController.sanitizeFileName(null));
        assertEquals("报告", OrchestratorController.sanitizeFileName(""));
        assertEquals("报告", OrchestratorController.sanitizeFileName("   "));
        assertEquals("报告", OrchestratorController.sanitizeFileName("..."));
    }

    @Test
    void resultHasNoPathSeparatorOrWildcard() {
        String s = OrchestratorController.sanitizeFileName("a/b\\c:d*e?f\"g<h>i|j\nk");
        for (char bad : new char[]{'/', '\\', ':', '*', '?', '"', '<', '>', '|', '\n'}) {
            assertFalse(s.indexOf(bad) >= 0, "结果仍含非法字符 " + bad + ": " + s);
        }
        assertTrue(s.length() > 0);
    }
}
