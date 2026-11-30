/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 导出封面红绿锁（2026-10-10）：
 * 报告名**不再**作为 `# 一级标题` 进正文（!885 曾这么做 → 报告名落在目录后面，像正文的一部分），
 * 改由各格式的**封面页**承载——PDF 是 HTML/CSS、Word 是往 document.xml 插 XML、Markdown 是纯文本。
 *
 * <p>口径（用户定）：报告名（最上、最大）→ 品牌色短横线 → 作者 → 日期 → 免责声明。
 * 不放品牌行（与作者行重复）、不放类型行、不显示智能体名。
 *
 * <p>三个 builder 都是纯函数，直测即可；封面不进 TOC 是**结构上**保证的——PDF 的封面是 HTML
 * （`buildToc` 只扫 markdown 的 `# ` 行）、Word 的封面是普通段落（无 Heading 样式、无书签，
 * 而 TOC 预填只认「书签 + Heading 样式」）。
 */
class ExportCoverTest {
    @Test
    void wordCover_fourSectionsCompleteWithPageBreak() {
        String xml = ReportExportService.buildCoverXml("示例科技集团综合尽职调查报告", "2026年10月10日");
        assertTrue(xml.contains("示例科技集团综合尽职调查报告"), "报告名");
        assertTrue(xml.contains("作者：金融研调报告工具"), "作者行（品牌名体现在这里）");
        assertTrue(xml.contains("日期：2026年10月10日"), "日期行");
        assertTrue(xml.contains("本报告由 AI 辅助生成，仅供内部研究参考，不构成投资建议。"), "免责声明");
        assertTrue(xml.contains("<w:br w:type=\"page\"/>"), "封面后必须分页");
        assertTrue(xml.contains("w:jc w:val=\"center\""), "封面内容居中");
        assertFalse(xml.contains("Heading"), "封面段落不得带 Heading 样式（否则会进 TOC）");
        assertFalse(xml.contains("bookmarkStart"), "封面不得带书签（TOC 预填认书签+Heading）");
    }

    @Test
    void wordCover_reportNameSpecialCharsEscaped() {
        String xml = ReportExportService.buildCoverXml("A&B <C> \"D\"", "2026年10月10日");
        assertTrue(xml.contains("A&amp;B &lt;C&gt; &quot;D&quot;"), "必须 XML 转义，否则 Word 报文档损坏");
        assertFalse(xml.contains("<C>"), "不得残留裸尖括号");
    }

    @Test
    void wordCover_blankDateOmitsDateLine() {
        String xml = ReportExportService.buildCoverXml("某报告", "");
        assertTrue(xml.contains("作者：金融研调报告工具"));
        assertFalse(xml.contains("日期："), "空日期不输出该行");
    }

    @Test
    void wordCover_blankReportNameFallsBackToDefault() {
        assertTrue(ReportExportService.buildCoverXml(null, "2026年10月10日").contains(">报告<"));
        assertTrue(ReportExportService.buildCoverXml("   ", null).contains(">报告<"));
    }

    @Test
    void pdfCover_structureHasTitleAndDisclaimer() {
        String html = ReportExportService.buildCoverHtml("示例科技集团综合尽职调查报告", "2026年10月10日");
        assertTrue(html.contains("class=\"cover\""), "封面容器（CSS 里有 page-break-after）");
        assertTrue(html.contains("class=\"cover-title\">示例科技集团综合尽职调查报告<"), "报告名");
        assertTrue(html.contains("class=\"cover-rule\""), "品牌色短横线");
        assertTrue(html.contains("作者：金融研调报告工具"), "作者行");
        assertTrue(html.contains("日期：2026年10月10日"), "日期行");
        assertTrue(html.contains("class=\"cover-disclaimer\""), "免责声明");
    }

    @Test
    void pdfCover_htmlEscaped() {
        String html = ReportExportService.buildCoverHtml("A&B <C>", null);
        assertTrue(html.contains("A&amp;B &lt;C&gt;"));
        assertFalse(html.contains("<C>"));
    }

    @Test
    void markdownCover_titleAuthorDateDisclaimerWithRule() {
        String md = ReportExportService.buildCoverMarkdown("示例科技集团综合尽职调查报告", "2026年10月10日");
        assertTrue(md.startsWith("# 示例科技集团综合尽职调查报告\n"), "md 封面以标题开头");
        assertTrue(md.contains("作者：金融研调报告工具"));
        assertTrue(md.contains("日期：2026年10月10日"));
        assertTrue(md.contains("> 本报告由 AI 辅助生成，仅供内部研究参考，不构成投资建议。"));
        assertTrue(md.trim().endsWith("---"), "封面与正文之间用分隔线隔开");
    }

    @Test
    void emptyFirstPageHeaderFooterParts_correctRootElements() {
        String hdr = ReportExportService.emptyHeaderFooterXml("hdr");
        String ftr = ReportExportService.emptyHeaderFooterXml("ftr");
        assertTrue(hdr.startsWith("<?xml"));
        assertTrue(hdr.contains("<w:hdr "), "页眉根元素必须是 w:hdr");
        assertTrue(ftr.contains("<w:ftr "), "页脚根元素必须是 w:ftr");
        assertTrue(hdr.contains("xmlns:w="), "必须声明 w 命名空间，否则 Word 判损坏");
        assertEquals(false, hdr.contains("PAGE"), "首页页脚不得含页码域");
    }
}
