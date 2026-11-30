/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import javax.xml.parsers.DocumentBuilderFactory;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Word 封面注入的红绿锁（2026-10-10）：本机没装 pandoc，跑不了完整链路，所以**直接喂一个最小
 * docx zip 给 {@code postProcess}**，断言产出的 OOXML 结构。
 *
 * <p>这一层最怕的是「Word 报文档损坏」，两个高危点都在这锁里：
 * <ol>
 *   <li><b>sectPr 子元素顺序</b>——CT_SectPr 是有序序列（headerReference* → footerReference* →
 *       … → pgNumType → titlePg），顺序错 Word 直接判损坏；</li>
 *   <li><b>注入后的 XML 必须仍是合法 XML</b>——报告名是自由文本，没转义就会破坏结构。</li>
 * </ol>
 */
class ExportDocxCoverTest {
    private static final String NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";

    /**
     * Pandoc 产物最小近似：TOC 域 + 一个 Heading1（带书签）+ 指定 sectPr。 
     *
     * @param sectPr 参数 sectPr。
     * @return 返回处理结果。
     */
    private static String fakeDocumentXml(String sectPr) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<w:document xmlns:w=\"" + NS + "\"><w:body>"
            + "<w:p><w:r><w:fldChar w:fldCharType=\"begin\"/></w:r>"
            + "<w:r><w:instrText xml:space=\"preserve\">TOC \\o \"1-3\" \\h</w:instrText></w:r>"
            + "<w:r><w:fldChar w:fldCharType=\"separate\"/></w:r>"
            + "<w:r><w:fldChar w:fldCharType=\"end\"/></w:r></w:p>"
            + "<w:p><w:bookmarkStart w:id=\"0\" w:name=\"ch1\"/><w:pPr><w:pStyle w:val=\"Heading1\"/></w:pPr>"
            + "<w:r><w:t>第一章 客户基本情况分析</w:t></w:r></w:p>"
            + sectPr + "</w:body></w:document>";
    }

    private static Path buildMinimalDocx(String sectPr) throws Exception {
        Map<String, String> parts = new LinkedHashMap<>();
        parts.put("[Content_Types].xml", "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
            + "<Default Extension=\"xml\" ContentType=\"application/xml\"/></Types>");
        parts.put("word/document.xml", fakeDocumentXml(sectPr));
        parts.put("word/_rels/document.xml.rels",
            "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
            + "<Relationship Id=\"rId1\""
            + " Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\""
            + " Target=\"styles.xml\"/></Relationships>");
        parts.put("word/styles.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<w:styles xmlns:w=\"" + NS + "\"></w:styles>");
        parts.put("word/settings.xml", "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
            + "<w:settings xmlns:w=\"" + NS + "\"><w:rsids/></w:settings>");

        Path p = Files.createTempFile("cover-test-", ".docx");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(p))) {
            for (Map.Entry<String, String> e : parts.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return p;
    }

    private static Map<String, String> unzip(byte[] bytes) throws Exception {
        Map<String, String> out = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                out.put(e.getName(), new String(zis.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    private static byte[] runPostProcessWithSectPr(String sectPr) throws Exception {
        Path in = buildMinimalDocx(sectPr);
        try {
            ReportExportService svc = new ReportExportService(null, "b", "pandoc");
            return svc.postProcess(in, "某报告", "2026年10月10日");
        } finally {
            Files.deleteIfExists(in);
        }
    }

    private static byte[] runPostProcess(String reportName) throws Exception {
        Path in = buildMinimalDocx("<w:sectPr />");
        try {
            ReportExportService svc = new ReportExportService(null, "b", "pandoc");
            return svc.postProcess(in, reportName, "2026年10月10日");
        } finally {
            Files.deleteIfExists(in);
        }
    }

    @Test
    void coverInjection_contentAndPageBreakInPlace() throws Exception {
        String doc = unzip(runPostProcess("示例科技集团综合尽职调查报告")).get("word/document.xml");
        assertTrue(doc.contains("示例科技集团综合尽职调查报告"), "封面标题");
        assertTrue(doc.contains("作者：金融研调报告工具"), "作者行");
        assertTrue(doc.contains("日期：2026年10月10日"), "日期行");
        assertTrue(doc.contains("<w:br w:type=\"page\"/>"), "封面后分页");
        // 封面必须在 TOC 域之前 → 顺序变成 封面 → 目录 → 正文
        assertTrue(doc.indexOf("示例科技集团综合尽职调查报告") < doc.indexOf("TOC \\o"),
            "封面必须排在 TOC 域之前");
    }

    @Test
    void firstPageDifferent_titlePgAndEmptyHeaderFooterRegistered() throws Exception {
        Map<String, String> out = unzip(runPostProcess("某报告"));
        String doc = out.get("word/document.xml");
        assertTrue(doc.contains("<w:titlePg/>"), "sectPr 必须带 titlePg（首页不同）");
        assertTrue(doc.contains("w:type=\"first\" r:id=\"rIdH2\""), "首页页眉引用");
        assertTrue(doc.contains("w:type=\"first\" r:id=\"rIdF2\""), "首页页脚引用");
        assertTrue(out.containsKey("word/header2.xml"), "首页页眉部件");
        assertTrue(out.containsKey("word/footer2.xml"), "首页页脚部件");
        assertTrue(out.get("word/header2.xml").contains("<w:hdr "), "页眉部件根元素");
        assertTrue(out.get("word/footer2.xml").contains("<w:ftr "), "页脚部件根元素");
        assertTrue(out.get("[Content_Types].xml").contains("header2.xml"), "Content_Types 注册");
        assertTrue(out.get("word/_rels/document.xml.rels").contains("rIdH2"), "rels 注册");
    }

    @Test
    void sectPrChildElementOrderMatchesSchema() throws Exception {
        String doc = unzip(runPostProcess("某报告")).get("word/document.xml");
        int h1 = doc.indexOf("w:type=\"default\" r:id=\"rIdH1\"");
        int h2 = doc.indexOf("w:type=\"first\" r:id=\"rIdH2\"");
        int f1 = doc.indexOf("w:type=\"default\" r:id=\"rIdF1\"");
        int f2 = doc.indexOf("w:type=\"first\" r:id=\"rIdF2\"");
        int sz = doc.indexOf("<w:pgSz");
        int mar = doc.indexOf("<w:pgMar");
        int pn = doc.indexOf("<w:pgNumType");
        int tp = doc.indexOf("<w:titlePg/>");
        assertTrue(h1 >= 0 && h2 > h1, "headerReference 必须在 footerReference 之前");
        assertTrue(f1 > h2 && f2 > f1, "footerReference 顺序：default 后接 first");
        assertTrue(sz > f2 && mar > sz, "pgSz 后接 pgMar（footerReference 之后）");
        assertTrue(pn > mar, "pgNumType 在 pgMar 之后");
        assertTrue(tp > pn, "titlePg 在 pgNumType 之后（CT_SectPr 序列）");
    }

    /**
     * 页面几何必须**显式写死**：实测 Pandoc 的 sectPr 里没有 pgSz/pgMar，页面尺寸全靠 Word 默认值——
     *  而封面是靠 w:spacing w:before 定位的，不写死就保证不了封面不跨页（2026-10-10 用户实测跨页）。 
     *
     * @throws Exception 异常。
     */
    @Test
    void sectPrExplicitlyPinsA4PageGeometry() throws Exception {
        String doc = unzip(runPostProcess("某报告")).get("word/document.xml");
        assertTrue(doc.contains("<w:pgSz w:w=\"11906\" w:h=\"16838\"/>"), "必须写死 A4 页面尺寸");
        assertTrue(doc.contains("<w:pgMar"), "必须写死页边距");
        assertTrue(doc.contains("w:top=\"1440\""), "页边距 1 英寸");
    }

    /**
     * Pandoc 真实产物里 sectPr 已含 footnotePr —— pgNumType/titlePg 必须排在它**之后**，
     *  否则违反 CT_SectPr 序列（pgNumType 的位置在 footnotePr 之后）。 
     *
     * @throws Exception 异常。
     */
    @Test
    void sectPrWithFootnotePr_tailElementsStillAfterIt() throws Exception {
        Map<String, String> out = unzip(runPostProcessWithSectPr(
            "<w:sectPr><w:footnotePr><w:numRestart w:val=\"eachSect\"/></w:footnotePr></w:sectPr>"));
        String doc = out.get("word/document.xml");
        int fn = doc.indexOf("<w:footnotePr>");
        int h1 = doc.indexOf("w:type=\"default\" r:id=\"rIdH1\"");
        int sz = doc.indexOf("<w:pgSz");
        int pn = doc.indexOf("<w:pgNumType");
        int tp = doc.indexOf("<w:titlePg/>");
        assertTrue(h1 < fn, "headerReference 必须排在 footnotePr 之前（schema 首段）");
        assertTrue(sz > fn && pn > fn && tp > fn, "pgSz/pgNumType/titlePg 必须排在 footnotePr 之后");
        assertTrue(doc.contains("</w:footnotePr>"), "原 footnotePr 必须原样保留");
    }

    /**
     * 封面总高度必须放得下一页——防止以后调段前间距把跨页问题重新引回来。 
     */
    @Test
    void wordCoverTotalHeightFitsOnePage() {
        String xml = ReportExportService.buildCoverXml("某报告", "2026年10月10日");
        int before = 0;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("w:before=\"(\\d+)\"").matcher(xml);
        while (m.find()) {
            before += Integer.parseInt(m.group(1));
        }
        // 固定开销：4 段 × pPrDefault after=200 + 分页符段 476 + 标题 598 + 作者/日期 276×2 + 声明 207
        int fixed = 800 + 476 + 598 + 276 + 276 + 207;
        int pageContent = 16838 - 2880;   // A4 高 − 上下页边距
        int total = before + fixed;
        // G.TYP.04：92% 阈值整数化——0.92=92/100 精确，total*100 <= pageContent*92 与原浮点比较
        // 对整数 total 严格等价（twips 量级 ~1.4e4，乘 100 远小于 int 上限，无溢出）
        assertTrue(total * 100 <= pageContent * 92,
            "封面总高 " + total + " twips 超过一页可用 " + pageContent + " 的 92%，会跨页");
    }

    @Test
    void afterInjectionDocumentXmlStillValidXml() throws Exception {
        String doc = unzip(runPostProcess("A&B <C> 报告")).get("word/document.xml");
        assertTrue(doc.contains("A&amp;B &lt;C&gt; 报告"), "报告名转义");
        // 真解析一遍：结构被破坏这里会抛
        DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(new ByteArrayInputStream(doc.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void noReportName_doesNotInjectCoverNorTitlePg() throws Exception {
        Map<String, String> out = unzip(runPostProcess(null));
        String doc = out.get("word/document.xml");
        assertFalse(doc.contains("<w:br w:type=\"page\"/>"), "无报告名不注入封面分页符");
        assertFalse(doc.contains("<w:titlePg/>"), "无封面则不需要首页不同");
        assertTrue(out.containsKey("word/header1.xml"), "常规页眉页脚照旧");
        assertFalse(out.containsKey("word/header2.xml"));
    }

    @Test
    void tocEntriesStillExtracted_coverNotInToc() throws Exception {
        String doc = unzip(runPostProcess("示例科技集团综合尽职调查报告")).get("word/document.xml");
        // 封面是普通段落（无书签 + 无 Heading 样式）→ TOC 预填扫不到它；
        // 目录里仍应有那一条真标题。
        assertTrue(doc.contains("第一章 客户基本情况分析"));
        assertFalse(doc.contains("Heading1\"/><w:r><w:t>示例科技集团综合尽职调查报告"),
            "封面不得被写成 Heading 样式");
    }
}
