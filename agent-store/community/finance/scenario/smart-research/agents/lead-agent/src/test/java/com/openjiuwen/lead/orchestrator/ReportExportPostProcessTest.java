/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * docx 导出后处理回归：目录条目文本提取 + settings.updateFields 位置 + PDF 角标 HTML 装饰。
 *
 * <p>这三个都是 2026-10-08 灰度实测暴露的坑（WPS 目录只有编号没标题 / 页码不更新 / 角标样式）。
 */
class ReportExportPostProcessTest {
    /** Pandoc 真实形态：标题「1.1 企业基本情况」被拆成编号 run + 正文 run 两个独立 <w:r>。 */
    private static final String HEADING2_SPLIT_RUNS =
            "<w:bookmarkStart w:id=\"9\" w:name=\"企业基本情况\"/>"
            + "<w:p><w:pPr><w:pStyle w:val=\"Heading2\"/></w:pPr>"
            + "<w:r><w:t xml:space=\"preserve\">1.1 </w:t></w:r>"
            + "<w:r><w:rPr><w:rFonts w:hint=\"eastAsia\"/></w:rPr>"
            + "<w:t xml:space=\"preserve\">企业基本情况</w:t></w:r></w:p>";

    private static final String HEADING1_SINGLE_RUN =
            "<w:bookmarkStart w:id=\"8\" w:name=\"ch1\"/>"
            + "<w:p><w:pPr><w:pStyle w:val=\"Heading1\"/></w:pPr>"
            + "<w:r><w:rPr><w:rFonts w:hint=\"eastAsia\"/></w:rPr>"
            + "<w:t xml:space=\"preserve\">客户基本情况分析</w:t></w:r></w:p>";

    @Test
    void tocEntry_joinsTextAcrossRuns() {
        List<String[]> entries = ReportExportService.extractTocEntries(HEADING2_SPLIT_RUNS);
        assertEquals(1, entries.size());
        assertEquals("企业基本情况", entries.get(0)[0]);
        assertEquals("2", entries.get(0)[1]);
        assertEquals("1.1 企业基本情况", entries.get(0)[2],
                "跨 run 的标题正文不能丢——旧实现只抓紧邻 <w:t>，目录会变成「1.1 ……… 1」");
    }

    @Test
    void tocEntry_singleRunHeading_unchanged() {
        List<String[]> entries = ReportExportService.extractTocEntries(HEADING1_SINGLE_RUN);
        assertEquals(1, entries.size());
        assertEquals("ch1", entries.get(0)[0]);
        assertEquals("1", entries.get(0)[1]);
        assertEquals("客户基本情况分析", entries.get(0)[2]);
    }

    @Test
    void tocEntry_noRawXmlLeaksIntoTitle() {
        List<String[]> entries = ReportExportService.extractTocEntries(HEADING2_SPLIT_RUNS);
        String title = entries.get(0)[2];
        assertFalse(title.contains("<w:"), "标题里不得残留 XML 标签: " + title);
        assertFalse(title.contains("w:rPr"), "标题里不得残留 XML 标签: " + title);
    }

    @Test
    void updateFields_insertedBeforeRsids_schemaOrder() {
        // CT_Settings 是定序 schema：updateFields 必须排在 rsids 之前，追加到 </w:settings> 前是错的
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("word/settings.xml",
                "<w:settings><w:savePreviewPicture/><w:rsids/><w:themeFontLang/><w:listSeparator/></w:settings>"
                        .getBytes(StandardCharsets.UTF_8));

        ReportExportService.addUpdateFields(entries);

        String out = new String(entries.get("word/settings.xml"), StandardCharsets.UTF_8);
        int update = out.indexOf("<w:updateFields");
        int rsids = out.indexOf("<w:rsids");
        assertTrue(update > 0, out);
        assertTrue(update < rsids, "updateFields 必须排在 rsids 之前（schema 定序）: " + out);
        assertTrue(out.indexOf("<w:savePreviewPicture") < update, "且须排在 savePreviewPicture 之后: " + out);
    }

    @Test
    void updateFields_appendedWhenNoAnchorElement() {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("word/settings.xml", "<w:settings><w:zoom/></w:settings>".getBytes(StandardCharsets.UTF_8));

        ReportExportService.addUpdateFields(entries);

        String out = new String(entries.get("word/settings.xml"), StandardCharsets.UTF_8);
        assertTrue(out.contains("<w:updateFields w:val=\"true\"/></w:settings>"), out);
    }

    @Test
    void updateFields_idempotent() {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("word/settings.xml",
                "<w:settings><w:updateFields w:val=\"true\"/><w:rsids/></w:settings>".getBytes(StandardCharsets.UTF_8));

        ReportExportService.addUpdateFields(entries);

        String out = new String(entries.get("word/settings.xml"), StandardCharsets.UTF_8);
        assertEquals(1, out.split("<w:updateFields", -1).length - 1, "重复调用不得重复插入: " + out);
    }

    @Test
    void hyperlinkAnchor_getsHistoryAttribute() {
        // Pandoc 产出的内链不带 w:history，WPS 会解析异常（Address 读成垃圾值 → GUI Ctrl+点击报"无法跳转"）
        String xml = "<w:hyperlink w:anchor=\"ch1\">"
                + "<w:r><w:t>第三章</w:t></w:r></w:hyperlink>"
                + "<w:hyperlink w:anchor=\"ch2\" w:history=\"1\"><w:r><w:t>第五章</w:t></w:r></w:hyperlink>";
        String out = ReportExportService.addHyperlinkHistory(xml);
        assertTrue(out.contains("<w:hyperlink w:anchor=\"ch1\" w:history=\"1\">"), out);
        assertEquals(2, out.split("w:history=\"1\"", -1).length - 1, "已带该属性的不得重复添加: " + out);
        assertFalse(out.contains("w:history=\"1\" w:history"), out);
    }

    @Test
    void hyperlinkExternal_getsHistoryAttribute() {
        // 2026-10-08 角标直链原文后，Pandoc 产的外链（r:id 形态）同样要补 w:history（Word 自产外链必带）
        String xml = "<w:hyperlink r:id=\"rId7\">"
                + "<w:r><w:rPr><w:vertAlign w:val=\"superscript\"/></w:rPr><w:t>[1]</w:t></w:r></w:hyperlink>";
        String out = ReportExportService.addHyperlinkHistory(xml);
        assertTrue(out.contains("<w:hyperlink r:id=\"rId7\" w:history=\"1\">"), out);
    }

    /**
     * 角标补上标（2026-10-21）：角标 markdown 已由 {@code ReportSourceAppendix.toPandocSafe} 降级为
     * {@code [\[n\]](URL)}（原 {@code ^…^} 形态在 Pandoc 扩展 markdown 下会被上标语法吃掉、成片退化），
     * 上标样式由此处按"链接文本恰为 [n]"补回。
     */
    @Test
    void badgeHyperlink_getsSuperscript() {
        // Pandoc 真实形态：外链 run 的 rPr 只有 rStyle
        String xml = "<w:hyperlink r:id=\"rId9\"><w:r><w:rPr><w:rStyle w:val=\"Hyperlink\" /></w:rPr>"
                + "<w:t xml:space=\"preserve\">[2]</w:t></w:r></w:hyperlink>";
        String out = ReportExportService.addBadgeSuperscript(xml);
        assertTrue(out.contains("<w:rStyle w:val=\"Hyperlink\" /><w:vertAlign w:val=\"superscript\" />"),
                "角标外链的 run 必须补上标: " + out);
    }

    /**
     * 文末「参考信源」条目链接文本是「[n] 标题 · 站点 · URL」，不得被误判为角标。 
     */
    @Test
    void referenceListHyperlink_notTouched() {
        String xml = "<w:hyperlink r:id=\"rId10\"><w:r><w:rPr><w:rStyle w:val=\"Hyperlink\" /></w:rPr>"
                + "<w:t xml:space=\"preserve\">[1] 示例平台A · https://a.example.com/x</w:t></w:r></w:hyperlink>";
        String out = ReportExportService.addBadgeSuperscript(xml);
        assertFalse(out.contains("superscript"), "清单条目不得补上标: " + out);
    }

    /**
     * 无 rStyle 的角标外链（Pandoc 视样式配置可能不产 rStyle）同样要补上标。 
     */
    @Test
    void badgeHyperlink_withoutRStyle_getsSuperscript() {
        String xml = "<w:hyperlink r:id=\"rId11\"><w:r><w:rPr></w:rPr>"
                + "<w:t xml:space=\"preserve\">[3]</w:t></w:r></w:hyperlink>";
        String out = ReportExportService.addBadgeSuperscript(xml);
        assertTrue(out.contains("<w:vertAlign w:val=\"superscript\" />"), out);
    }

    /**
     * 真实 flexmark 渲染管线上锁角标/清单链接 HTML 形态（与 ReportExportService MD_PARSER 同配置）：
     * 角标 {@code [^\[n\]^](URL)} → {@code <a href="URL"><sup>[n]</sup></a>}；清单条目 URL 尖括号
     * autolink → {@code <a href="URL">URL</a>}。链接样式走默认（蓝+下划线，与 Word Hyperlink
     * 字符样式一致——2026-10-08 用户报障「PDF 角标没有高亮」后 a.cite 去色规则已移除）。
     * 防转义/链接语法回归（写错顺序 ^[ 在前 Pandoc 会丢链接，2026-10-08 实测）。
     */
    @Test
    void flexmarkPipeline_badgeExternalLinkShape() {
        com.vladsch.flexmark.util.data.MutableDataSet options = new com.vladsch.flexmark.util.data.MutableDataSet();
        options.set(com.vladsch.flexmark.parser.Parser.EXTENSIONS, java.util.Arrays.asList(
                com.vladsch.flexmark.ext.tables.TablesExtension.create(),
                com.vladsch.flexmark.ext.gfm.strikethrough.StrikethroughExtension.create(),
                com.vladsch.flexmark.ext.gfm.tasklist.TaskListExtension.create(),
                com.vladsch.flexmark.ext.autolink.AutolinkExtension.create(),
                com.vladsch.flexmark.ext.anchorlink.AnchorLinkExtension.create(),
                com.vladsch.flexmark.ext.superscript.SuperscriptExtension.create(),
                com.vladsch.flexmark.ext.attributes.AttributesExtension.create()));
        com.vladsch.flexmark.parser.Parser parser = com.vladsch.flexmark.parser.Parser.builder(options).build();
        com.vladsch.flexmark.html.HtmlRenderer renderer = com.vladsch.flexmark.html.HtmlRenderer.builder(options).build(
                );

        String md = "# 客户基本情况分析 {#ch1}\n\n"
                + "登陆科创板[来源：示例平台A, https://m.example-source.cn/x]。详见[来源：前序章节第一章]。\n\n";
        // ReportSourceAppendix 成文后的正文形态（角标=直链原文、跨章互引=静默剥离、文末清单由它追加）
        String appendixOut = com.openjiuwen.framework.citation.ReportSourceAppendix.apply(
                md, com.openjiuwen.framework.citation.ReportSourceAppendix.chapterSet(1), java.util.Map.of());
        String html = renderer.render(parser.parse(appendixOut));
        assertTrue(html.contains("<a href=\"https://m.example-source.cn/x\"><sup>[1]</sup></a>"),
                "角标=外链+上标: " + html);
        // 2026-10-14 回退「可点滚章」：跨章互引不再产 [第X章](#chN) 内链，注记整体剥除正文闭合
        // （h1 标题自带 #ch1 锚链属章节锚点机制，负断言须用链文本「第一章」区分）
        assertTrue(html.contains("详见。"), "互引注记静默剥离,正文闭合: " + html);
        assertFalse(html.contains(">第一章</a>"), "跨章互引不再产内链: " + html);
        // 清单标题改名「参考信源」；条目 URL 尖括号 autolink 在 flexmark 下成链（PDF 可点）
        assertTrue(html.contains("参考信源"), "清单标题=参考信源: " + html);
        assertTrue(html.contains(
                "[1] 示例平台A · <a href=\"https://m.example-source.cn/x\">https://m.example-source.cn/x</a>"),
                "条目 URL 成链: " + html);
        assertFalse(html.contains("来源"), "注记不残留: " + html);
    }
}
