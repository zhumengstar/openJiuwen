/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import com.vladsch.flexmark.html.HtmlRenderer;
import com.vladsch.flexmark.parser.Parser;
import com.vladsch.flexmark.util.data.MutableDataSet;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.errors.MinioException;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import com.openjiuwen.framework.citation.ReportSourceAppendix;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * 报告导出服务（框架级公共能力，所有报告 Agent 共用），支持 PDF / Word(.docx) / Markdown 三种格式。
 * 
 * <p>PDF：Markdown → flexmark 转 HTML → 套入带中文字体的 HTML 模板 → openhtmltopdf 转 PDF → MinIO 存储。
 * <p>Word：Markdown → 调 Pandoc 外部进程（md → docx，Heading 样式/表格/TOC 域由 Pandoc 生成）→ Java 内嵌后处理
 * （目录中文化 + 预填 TOC 条目 + 表格填满 + 页码/页眉/页脚）→ MinIO 存储。
 * <p>Markdown：原样 UTF-8 字节 → MinIO 存储。
 *
 * @since v1.0.0
 */
@Component
public class ReportExportService {
    // ===================== 封面（2026-10-10） =====================
    // 口径（用户定）：报告名（最上、最大）→ 品牌色短横线 → 作者 → 日期 → 免责声明。
    // 不放品牌行（与作者行重复）、不放类型行、不显示智能体名。
    // 三种格式各自渲染封面：PDF = HTML/CSS，Word = 往 document.xml 插 XML，Markdown = 纯文本。
    // 报告名**不再**作为 `# 一级标题` 进正文（!885 曾这么做 → 报告名落在目录后面，像正文的一部分）。
    /** 封面作者行——品牌名「金融研调报告」体现在这里（不另设品牌行，会重复）。 */
    static final String COVER_AUTHOR = "金融研调报告工具";

    /** 封面免责声明（AI 生成场景的常规声明）。 */
    static final String COVER_DISCLAIMER = "本报告由 AI 辅助生成，仅供内部研究参考，不构成投资建议。";
    private static final Logger log = LoggerFactory.getLogger(ReportExportService.class);

    /** Markdown 解析器（flexmark，PDF 导出用） */
    private static final Parser MD_PARSER;
    private static final HtmlRenderer MD_RENDERER;
    // ==================== docx 后处理（纯 JDK zip + 正则） ====================

    private static final Pattern TBLW_AUTO = Pattern.compile("<w:tblW[^>]*w:type=\"auto\"[^>]*/>");
    private static final Pattern TOC_SEP_END = Pattern.compile(
            "(<w:fldChar w:fldCharType=\"separate\"[^/]*/>)(<w:fldChar w:fldCharType=\"end\"[^/]*/>)");

    /**
     * 标题段落提取：匹配含 HeadingN 样式的段落，抓<b>整段</b>（group(3)）再由 {@link #WTEXT} 抽出全部
     * {@code <w:t>} 文本拼接。group(1)=bookmark，group(2)=Heading 级别。
     *
     * <p>⚠ 2026-10-08 修正：旧正则用 {@code (?:<w:t…>…</w:t>)+} 只抓<b>紧邻</b>的 {@code <w:t>}，而 Pandoc
     * 把「1.1 企业基本情况」拆成两个独立 run（{@code <w:r><w:t>1.1 </w:t></w:r><w:r><w:rPr>…</w:rPr><w:t>企业基本情况</w:t></w:r>}），
     * 中间隔着 {@code </w:r><w:r>} → 只抓到编号，目录条目变成「1.1 ……… 1」没有标题（WPS 实测）。
     * 改为整段捕获后按 {@code <w:t>} 全量抽取，跨 run 也能拼全。
     */
    private static final Pattern HEADING_ENTRY = Pattern.compile(
            "<w:bookmarkStart[^>]*w:name=\"([^\"]+)\"[^>]*/>.*?"
            + "<w:pStyle w:val=\"Heading([0-9])\"[^>]*/>(.*?)</w:p>", Pattern.DOTALL);

    /** 提取 <w:t>..</w:t> 内的纯文本（去标签），用于拼接多 run 标题。 */
    private static final Pattern WTEXT = Pattern.compile("<w:t[^>]*>([^<]*)</w:t>");
    private static final String FONT_RPR =
            "<w:rFonts w:ascii=\"Microsoft YaHei\" w:hAnsi=\"Microsoft YaHei\" w:eastAsia=\"宋体\"/>"
            + "<w:sz w:val=\"20\"/><w:szCs w:val=\"20\"/>";

    /** 尚未带 {@code w:history} 的超链接（内链外链都算）：group(1)=属性串。 */
    private static final Pattern HYPERLINK_WITHOUT_HISTORY = Pattern.compile(
            "<w:hyperlink(?![^>]*w:history)([^>]*)>");

    /** 正文角标外链：链接文本<b>恰为</b> {@code [n]} 的 {@code <w:hyperlink r:id>}（Pandoc 产）。
     *  文末「参考信源」条目的链接文本是 {@code [n] 标题 · 站点 · URL}，不匹配本式，不受影响。 */
    private static final Pattern BADGE_LINK = Pattern.compile(
            "(<w:hyperlink r:id=\"[^\"]+\"><w:r><w:rPr>)"
            + "((?:<w:rStyle w:val=\"Hyperlink\" />)?)"
            + "(</w:rPr><w:t xml:space=\"preserve\">\\[\\d+\\]</w:t></w:r></w:hyperlink>)");

    static {
        MutableDataSet options = new MutableDataSet();
        options.set(Parser.EXTENSIONS, java.util.Arrays.asList(
                com.vladsch.flexmark.ext.tables.TablesExtension.create(),
                com.vladsch.flexmark.ext.gfm.strikethrough.StrikethroughExtension.create(),
                com.vladsch.flexmark.ext.gfm.tasklist.TaskListExtension.create(),
                com.vladsch.flexmark.ext.autolink.AutolinkExtension.create(),
                com.vladsch.flexmark.ext.anchorlink.AnchorLinkExtension.create(),
                // 上标：报告正文来源角标 `^\[1\]^`（ReportSourceAppendix 产出）渲染为 <sup>，
                // 与 docx 链路 Pandoc 的同一语法对齐；不挂本扩展 PDF 会裸显 ^\[1\]^ 字面。
                com.vladsch.flexmark.ext.superscript.SuperscriptExtension.create(),
                // 属性：章节/清单标题的显式锚点 `{#ch1}` / `{#refs}`（跨章互引与角标内链的落点）。
                // 不挂本扩展 `{#ch1}` 会作为字面文字留在标题里。
                com.vladsch.flexmark.ext.attributes.AttributesExtension.create()
        ));
        MD_PARSER = Parser.builder(options).build();
        MD_RENDERER = HtmlRenderer.builder(options).build();
    }

    private final MinioClient minio;
    private final String bucket;
    private final String pandocBin;

    public ReportExportService(MinioClient minio,
                               @Value("${minio.uploads-bucket:uploads}") String bucket,
                               @Value("${pandoc.bin:pandoc}") String pandocBin) {
        this.minio = minio;
        this.bucket = bucket;
        this.pandocBin = pandocBin;
    }

    /**
     * 导出报告为 PDF，上传到 MinIO，返回 PDF 字节。
     *
     * @param reportName 报告名（封面标题；调用方已算好，见 OrchestratorController#resolveReportName）
     * @param coverDate  封面日期文本（如「2026年10月10日」，导出当天）
     * @param sessionId 会话ID。
     * @param markdown Markdown。
     * @return 返回处理结果。
     * @throws IOException 渲染/上传的 IO 异常。
     * @throws MinioException MinIO 上传异常。
     * @throws InvalidKeyException MinIO 鉴权签名异常。
     * @throws NoSuchAlgorithmException MinIO 签名算法异常。
     */
    public byte[] exportPdf(String sessionId, String markdown, String reportName, String coverDate)
            throws IOException, MinioException, InvalidKeyException, NoSuchAlgorithmException {
        // 0. 表格补空行：flexmark GFM 表格要求表格块（| 开头行）前有空行才识别为 <table>，
        //    否则当普通段落渲染成竖线文本。模型输出的表格常紧贴上文无空行 → 这里补齐。
        String effectiveMarkdown = ensureTableBlankLine(markdown);

        // 1. Markdown → HTML（角标/清单 URL/跨章内链均为普通 <a>，默认链接样式——与 Word 一致）
        String bodyHtml = MD_RENDERER.render(MD_PARSER.parse(effectiveMarkdown));

        // 2. 提取一级标题生成目录
        String tocHtml = buildToc(effectiveMarkdown);

        // 3. 套入 HTML 模板：封面 → 目录 → 正文（封面自带 page-break-after，目录也是）
        String fullHtml = wrapHtml(buildCoverHtml(reportName, coverDate) + tocHtml + bodyHtml);

        // 3. JSoup 清洗：修复非标准 HTML 标签（如未闭合的 <br>、裸 & 等），输出合法 XHTML
        Document doc = Jsoup.parse(fullHtml);
        doc.outputSettings().syntax(Document.OutputSettings.Syntax.xml);
        String cleanHtml = doc.html();

        // 4. HTML → PDF
        byte[] pdfBytes = htmlToPdf(cleanHtml);

        // 5. 上传到 MinIO（持久化）
        String objectName = "reports/" + (sessionId != null ? sessionId : "unknown")
                + "/report-" + System.currentTimeMillis() + ".pdf";
        try (InputStream is = new ByteArrayInputStream(pdfBytes)) {
            minio.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectName)
                    .stream(is, pdfBytes.length, -1)
                    .contentType("application/pdf")
                    .build());
        }
        log.info("Report PDF saved to MinIO: {}/{} ({} bytes)", bucket, objectName, pdfBytes.length);
        return pdfBytes;
    }

    /**
     * 导出报告为 Word（.docx），上传到 MinIO，返回 .docx 字节。
     * 
     * <p>调用 Pandoc 外部进程将 Markdown 转 docx（Heading 样式 / 表格 / TOC 域由 Pandoc 保证），
     * 再做 Java 内嵌后处理：目录中文化 + TOC 域预填条目 + 表格 100% 填满 + 页码 + 页眉/页脚。
     *
     * @param headerTitle 页眉文本（= 报告名；null 时用默认）
     * @param coverDate   封面日期文本（如「2026年10月10日」，导出当天）
     * @param sessionId 会话ID。
     * @param markdown Markdown。
     * @return 返回导出DOCX的结果。
     * @throws IOException 渲染/pandoc/上传的 IO 异常。
     * @throws MinioException MinIO 上传异常。
     * @throws InvalidKeyException MinIO 鉴权签名异常。
     * @throws NoSuchAlgorithmException MinIO 签名算法异常。
     */
    public byte[] exportDocx(String sessionId, String markdown, String headerTitle, String coverDate)
            throws IOException, MinioException, InvalidKeyException, NoSuchAlgorithmException {
        Path tmpDir = Files.createTempDirectory("report-docx-");
        Path mdFile = tmpDir.resolve("report.md");
        Path docxFile = tmpDir.resolve("report.docx");
        byte[] docxBytes;
        try {
            // 0. 角标降级：正文角标 [^\[n\]^](URL) 里的 ^…^ 与 Pandoc 上标语法、[^…] 与脚注语法同形，
            //    文档一长 Pandoc 会跨角标错位配对、成片退化为字面 markdown（读者直接看到网页链接）。
            //    与 exportPdf 的 ensureTableBlankLine 同款——渲染器专属的 markdown 适配，只在 Word 路径做；
            //    上标样式由 postProcess 的 addBadgeSuperscript 补回。
            String pandocSafeMarkdown = ReportSourceAppendix.toPandocSafe(markdown);
            Files.writeString(mdFile, pandocSafeMarkdown, StandardCharsets.UTF_8);

            // 1. Pandoc: markdown → docx（含目录域，深度 3）
            runPandoc(mdFile, docxFile);

            // 2. Java 内嵌后处理（封面/目录/表格/页码/页眉页脚）
            docxBytes = postProcess(docxFile, headerTitle, coverDate);
        } finally {
            deleteRecursively(tmpDir.toFile());
        }

        // 3. 上传 MinIO
        String objectName = "reports/" + (sessionId != null ? sessionId : "unknown")
                + "/report-" + System.currentTimeMillis() + ".docx";
        try (InputStream is = new ByteArrayInputStream(docxBytes)) {
            minio.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectName)
                    .stream(is, docxBytes.length, -1)
                    .contentType("application/vnd.openxmlformats-officedocument.wordprocessingml.document")
                    .build());
        }
        log.info("Report DOCX saved to MinIO: {}/{} ({} bytes)", bucket, objectName, docxBytes.length);
        return docxBytes;
    }

    /**
     * 调用 pandoc 将 markdown 转 docx。 
     *
     * @param mdFile 参数 mdFile。
     * @param docxFile DOCX文件。
     * @throws IOException 进程启动/读取输出/文件校验的 IO 异常。
     */
    private void runPandoc(Path mdFile, Path docxFile) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(pandocBin);
        cmd.add("-f");
        cmd.add("markdown");
        cmd.add("-t");
        cmd.add("docx");
        cmd.add("--toc");
        cmd.add("--toc-depth=3");
        cmd.add(mdFile.toString());
        cmd.add("-o");
        cmd.add(docxFile.toString());

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        // 收集输出（错误时打日志）
        StringBuilder out = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                out.append(line).append('\n');
            }
        }
        boolean isFinished;
        try {
            isFinished = p.waitFor(30, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            p.destroyForcibly();
            throw new IllegalStateException("pandoc 转换被中断: " + cmd, ie);
        }
        if (!isFinished) {
            p.destroyForcibly();
            throw new IllegalStateException("pandoc 转换超时（30s）: " + cmd);
        }
        if (p.exitValue() != 0) {
            throw new IllegalStateException("pandoc 转换失败 exit=" + p.exitValue() + ": " + out);
        }
        if (!Files.exists(docxFile) || Files.size(docxFile) == 0) {
            throw new IllegalStateException("pandoc 未生成 docx 文件");
        }
        log.info("pandoc md→docx OK: {} bytes", Files.size(docxFile));
    }

    /**
     * PDF 表格补空行：flexmark GFM 表格要求表格块前有空行。
     * 遍历行，若当前行是表格行（去掉首尾空格后以 | 开头）且上一行非空非表格行，则补一个空行。
     *
     * @param markdown Markdown。
     * @return 返回处理结果。
     */
    static String ensureTableBlankLine(String markdown) {
        if (markdown == null || markdown.indexOf('|') < 0) {
            return markdown;
        }
        String[] lines = markdown.split("\n", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            String cur = lines[i];
            String trimmed = cur.strip();
            boolean isTableRow = trimmed.startsWith("|");
            if (isTableRow && i > 0) {
                String prev = lines[i - 1].strip();
                // 上一行非空且非表格行 → 前面补空行
                if (!prev.isEmpty() && !prev.startsWith("|")) {
                    sb.append('\n');
                }
            }
            sb.append(cur);
            if (i < lines.length - 1) {
                sb.append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * 对 Pandoc 生成的 docx 字节做后处理：
     * 封面页 + 目录中文化 + TOC 域预填标准条目（TOCn 样式 + 超链接 + 点线 + PAGEREF 页码）+ 表格填满 +
     * 页码（页脚 PAGE/NUMPAGES）+ 页眉 + settings.updateFields。
     *
     * @param docxFile DOCX文件。
     * @param headerTitle 请求头标题。
     * @param coverDate 封面日期。
     * @return 返回处理结果。
     * @throws IOException 处理失败时抛出。
     */
    byte[] postProcess(Path docxFile, String headerTitle, String coverDate) throws IOException {
        // 读 zip 到内存
        Map<String, byte[]> entries = readZipEntries(docxFile);
        String documentXml = new String(entries.getOrDefault("word/document.xml", new byte[0]),
                StandardCharsets.UTF_8);

        // 0. 封面页（2026-10-10）：插到 <w:body> 开标签之后——即 Pandoc 的 TOC 域**之前**，
        //    于是顺序变成 封面 → 目录 → 正文。封面内容用非 Heading 样式，不进 TOC 域。
        //    headerTitle 传的就是报告名（调用方 OrchestratorController 已算好），封面标题复用它。
        documentXml = injectCover(documentXml, headerTitle, coverDate);

        // 1. 表格 100% 填满
        documentXml = TBLW_AUTO.matcher(documentXml).replaceAll("<w:tblW w:w=\"5000\" w:type=\"pct\"/>");

        // 1b. 内链补 w:history：Pandoc 生成的 <w:hyperlink w:anchor> 不带该属性，WPS 会解析异常
        //     （COM 实测 Address 被读成垃圾值 'h'，Word 自产内链是 ''）——GUI 的 Ctrl+点击优先按
        //     Address 当外链目标打开，于是报"无法跳转"（COM 的 Follow 走 SubAddress 所以能跳）。
        documentXml = addHyperlinkHistory(documentXml);

        // 1c. 角标补上标：角标 markdown 已被 toPandocSafe 降级为 [\[n\]](URL)（原 ^…^ 形态会被
        //     Pandoc 上标语法吃掉），上标样式在这里按"链接文本恰为 [n]"补回。
        documentXml = addBadgeSuperscript(documentXml);

        // 2/3. TOC 标题中文化 + 提取标题书签，生成标准 TOC 条目填入 separate/end 之间
        documentXml = fillToc(documentXml);

        // 4. 页眉 / 页脚（页码）+ 分节引用
        boolean isCoverInjected = headerTitle != null && !headerTitle.isBlank();
        putHeaderFooter(entries, headerTitle, isCoverInjected);
        // 4a. Content_Types 注册
        updateContentTypes(entries, isCoverInjected);
        // 4b. document.xml.rels 注册 header/footer 关系
        updateDocumentRels(entries, isCoverInjected);
        // 4c. sectPr：页眉页脚引用放**最前**，页面几何 + pgNumType + titlePg 放**最后**。
        documentXml = applySectPr(documentXml, isCoverInjected);
        entries.put("word/document.xml", documentXml.getBytes(StandardCharsets.UTF_8));

        // 5. styles.xml 加 TOC1/2/3 样式
        addTocStyles(entries);

        // 6. settings.xml 加 updateFields
        addUpdateFields(entries);

        // 写回 zip
        return writeZipEntries(entries);
    }

    /**
     * 读 zip 全部条目到内存（按原顺序）。
     *
     * @param docxFile DOCX文件。
     * @return 条目名 → 字节。
     * @throws IOException 读取失败时抛出。
     */
    private static Map<String, byte[]> readZipEntries(Path docxFile) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(docxFile))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                entries.put(e.getName(), zis.readAllBytes());
            }
        }
        return entries;
    }

    /**
     * 写回 zip（保持条目顺序）。
     *
     * @param entries 条目名 → 字节。
     * @return DOCX 字节。
     * @throws IOException 写入失败时抛出。
     */
    private static byte[] writeZipEntries(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream zipBuf = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(zipBuf)) {
            for (Map.Entry<String, byte[]> en : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(en.getKey()));
                zos.write(en.getValue());
                zos.closeEntry();
            }
        }
        return zipBuf.toByteArray();
    }

    /**
     * 在 &lt;w:body&gt; 开标签后注入封面（非 Heading 样式，不进 TOC 域）。
     *
     * @param documentXml document.xml 文本。
     * @param headerTitle 封面标题（同时用作页眉报告名）。
     * @param coverDate 封面日期。
     * @return 注入封面后的 document.xml 文本。
     */
    private static String injectCover(String documentXml, String headerTitle, String coverDate) {
        if (headerTitle == null || headerTitle.isBlank()) {
            return documentXml;
        }
        String coverXml = buildCoverXml(headerTitle, coverDate);
        int bodyIdx = documentXml.indexOf("<w:body>");
        if (bodyIdx < 0) {
            log.warn("docx postprocess: <w:body> not found, skip cover injection");
            return documentXml;
        }
        int insertAt = bodyIdx + "<w:body>".length();
        return documentXml.substring(0, insertAt) + coverXml + documentXml.substring(insertAt);
    }

    /**
     * TOC 标题中文化 + 提取标题书签生成标准 TOC 条目填入 separate/end 之间。
     *
     * @param documentXml document.xml 文本。
     * @return 填充 TOC 后的 document.xml 文本。
     */
    private static String fillToc(String documentXml) {
        String xml = documentXml.replace("Table of Contents", "目 录");
        List<String[]> tocEntries = extractTocEntries(xml);
        StringBuilder tocXml = new StringBuilder();
        for (String[] e : tocEntries) {
            tocXml.append(tocEntryP(Integer.parseInt(e[1]), e[0], e[2]));
        }
        if (tocEntries.size() > 0) {
            Matcher sm = TOC_SEP_END.matcher(xml);
            if (sm.find()) {
                // ⚠ 结构修复（2026-10-08）：Pandoc 的 TOC 域（begin/instrText/separate/end）整段装在一个
                // <w:r> 里，而 TOC 条目是**段落级**内容——直接插到 separate/end 之间会得到
                // <w:r><w:p>…</w:p></w:r>，这是非法 OOXML（run 只能装行内内容）。
                // 后果：WPS 解析失败→文档内超链接全部失效（Ctrl+点击"无法跳转"）；Word 容错恢复时
                // 把正文超链接错认成目录域的一部分→点击跳回目录。正解：separate 后先闭合 run 与段落，
                // 条目各成段落，再开新段落放 end（end 后原有的 </w:r></w:p> 正好闭合它）。
                xml = sm.replaceFirst(Matcher.quoteReplacement(
                        sm.group(1) + "</w:r></w:p>" + tocXml + "<w:p><w:r>" + sm.group(2)));
            }
        }
        log.info("docx postprocess: {} toc entries", tocEntries.size());
        return xml;
    }

    /**
     * 写入页眉/页脚（封面存在时追加首页专用的空页眉页脚）。
     *
     * @param entries zip 条目表。
     * @param headerTitle 页眉报告名。
     * @param isCoverInjected 是否注入了封面。
     */
    private static void putHeaderFooter(Map<String, byte[]> entries, String headerTitle,
            boolean isCoverInjected) {
        entries.put("word/header1.xml", headerXml(headerTitle).getBytes(StandardCharsets.UTF_8));
        entries.put("word/footer1.xml", footerXml().getBytes(StandardCharsets.UTF_8));
        // 4-0. 首页（封面）用**空**页眉页脚 + w:titlePg（首页不同）：封面不挂报告名页眉，也不显示「第 1 页」
        if (isCoverInjected) {
            entries.put("word/header2.xml", emptyHeaderFooterXml("hdr").getBytes(StandardCharsets.UTF_8));
            entries.put("word/footer2.xml", emptyHeaderFooterXml("ftr").getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * sectPr 注入：页眉页脚引用放**最前**，页面几何 + pgNumType + titlePg 放**最后**。
     *
     * <p>⚠️ 按 CT_SectPr 的 schema 序列：headerReference* → footerReference* → footnotePr →
     * … → pgSz → pgMar → … → pgNumType → … → titlePg。Pandoc 产的 sectPr 里已有 footnotePr，
     * 所以 pgNumType/titlePg 不能跟着 header/footer 一起插在最前（那会排在 footnotePr 之前）。
     *
     * <p>⚠️ 页面几何必须**显式写死**：实测 Pandoc 的 sectPr 里**没有 pgSz/pgMar**，
     * 页面尺寸完全交给 Word 默认值（Letter 还是 A4 取决于本机默认），而封面是靠
     * w:spacing w:before 定位的——不写死就无法保证封面不跨页（2026-10-10 用户实测跨页）。
     * A4 + 1 英寸页边距，与 PDF（openhtmltopdf 默认 A4）口径一致。
     *
     * @param documentXml document.xml 文本。
     * @param isCoverInjected 是否注入了封面。
     * @return 注入 sectPr 后的 document.xml 文本。
     */
    private static String applySectPr(String documentXml, boolean isCoverInjected) {
        String sectHeadRefs = "<w:headerReference w:type=\"default\" r:id=\"rIdH1\"/>"
                + (isCoverInjected ? "<w:headerReference w:type=\"first\" r:id=\"rIdH2\"/>" : "")
                + "<w:footerReference w:type=\"default\" r:id=\"rIdF1\"/>"
                + (isCoverInjected ? "<w:footerReference w:type=\"first\" r:id=\"rIdF2\"/>" : "");
        String sectTailRefs = "<w:pgSz w:w=\"11906\" w:h=\"16838\"/>"
                + "<w:pgMar w:top=\"1440\" w:right=\"1440\" w:bottom=\"1440\" w:left=\"1440\""
                + " w:header=\"851\" w:footer=\"992\" w:gutter=\"0\"/>"
                + "<w:pgNumType w:start=\"1\"/>"
                + (isCoverInjected ? "<w:titlePg/>" : "");
        if (documentXml.contains("<w:sectPr />")) {
            return documentXml.replace("<w:sectPr />",
                "<w:sectPr>" + sectHeadRefs + sectTailRefs + "</w:sectPr>");
        }
        if (!documentXml.contains("<w:sectPr>")) {
            return documentXml;
        }
        int idx = documentXml.indexOf("<w:sectPr>") + "<w:sectPr>".length();
        String xml = documentXml.substring(0, idx) + sectHeadRefs + documentXml.substring(idx);
        int end = xml.lastIndexOf("</w:sectPr>");
        if (end > idx) {
            xml = xml.substring(0, end) + sectTailRefs + xml.substring(end);
        }
        return xml;
    }

    /**
     * 标准 TOC 条目段落：TOCn 样式 + 标题超链接 + tab 点线 + PAGEREF 页码域。 
     *
     * @param level 级别。
     * @param anchor 锚点。
     * @param text 文本。
     * @return 返回处理结果。
     */
    private static String tocEntryP(int level, String anchor, String text) {
        String style = level <= 3 ? ("TOC" + level) : "TOC3";
        return "<w:p><w:pPr><w:pStyle w:val=\"" + style + "\"/>"
                + "<w:tabs><w:tab w:val=\"right\" w:leader=\"dot\" w:pos=\"9360\"/></w:tabs>"
                + "</w:pPr>"
                + "<w:hyperlink w:anchor=\"" + anchor + "\" w:history=\"1\">"
                + "<w:r><w:rPr>" + FONT_RPR + "</w:rPr>"
                + "<w:t xml:space=\"preserve\">" + xmlEscape(text) + "</w:t></w:r></w:hyperlink>"
                + "<w:r><w:rPr>" + FONT_RPR + "</w:rPr><w:tab/></w:r>"
                // w:dirty=true：预填的页码只是占位（真实页码要排版后才知道），标记为脏
                // 让打开方在更新域时重算（Word 由 settings.updateFields 触发，WPS 亦认 dirty）。
                + "<w:fldSimple w:instr=\" PAGEREF " + anchor + " \\h \" w:dirty=\"true\">"
                + "<w:r><w:rPr>" + FONT_RPR + "</w:rPr><w:t>1</w:t></w:r></w:fldSimple>"
                + "</w:p>";
    }
    private static String headerXml(String title) {
        String t = title == null || title.isBlank() ? "金融研调报告" : title;
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<w:hdr xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" "
                + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">"
                + "<w:p><w:pPr><w:jc w:val=\"center\"/></w:pPr>"
                + "<w:r><w:rPr>" + FONT_RPR + "<w:color w:val=\"888888\"/></w:rPr>"
                + "<w:t>" + xmlEscape(t) + "</w:t></w:r></w:p></w:hdr>";
    }

    private static String footerXml() {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<w:ftr xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" "
                + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">"
                + "<w:p><w:pPr><w:jc w:val=\"center\"/></w:pPr>"
                + "<w:r><w:rPr>" + FONT_RPR + "</w:rPr><w:t>第 </w:t></w:r>"
                + "<w:fldSimple w:instr=\" PAGE \"><w:r><w:t>1</w:t></w:r></w:fldSimple>"
                + "<w:r><w:rPr>" + FONT_RPR + "</w:rPr><w:t> 页 共 </w:t></w:r>"
                + "<w:fldSimple w:instr=\" NUMPAGES \"><w:r><w:t>1</w:t></w:r></w:fldSimple>"
                + "<w:r><w:rPr>" + FONT_RPR + "</w:rPr><w:t> 页</w:t></w:r>"
                + "</w:p></w:ftr>";
    }

    private static void updateContentTypes(Map<String, byte[]> entries, boolean hasFirstPageParts) {
        String ctKey = "[Content_Types].xml";
        if (!entries.containsKey(ctKey)) {
            return;
        }
        String ct = new String(entries.get(ctKey), StandardCharsets.UTF_8);
        if (!ct.contains("header1.xml")) {
            String adds = "<Override PartName=\"/word/header1.xml\" "
                    + "ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.header+xml\" />"
                    + "<Override PartName=\"/word/footer1.xml\" "
                    + "ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.footer+xml\" />";
            ct = ct.replace("</Types>", adds + "</Types>");
            entries.put(ctKey, ct.getBytes(StandardCharsets.UTF_8));
        }
        // 首页（封面）用的空页眉页脚部件（w:titlePg 首页不同）
        if (hasFirstPageParts && !ct.contains("header2.xml")) {
            String adds = "<Override PartName=\"/word/header2.xml\" "
                    + "ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.header+xml\" />"
                    + "<Override PartName=\"/word/footer2.xml\" "
                    + "ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.footer+xml\" />";
            ct = ct.replace("</Types>", adds + "</Types>");
            entries.put(ctKey, ct.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void updateDocumentRels(Map<String, byte[]> entries, boolean hasFirstPageParts) {
        String relsKey = "word/_rels/document.xml.rels";
        if (!entries.containsKey(relsKey)) {
            return;
        }
        String rels = new String(entries.get(relsKey), StandardCharsets.UTF_8);
        if (!rels.contains("rIdH1")) {
            String adds = "<Relationship "
                    + "Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/header\" "
                    + "Id=\"rIdH1\" Target=\"header1.xml\" />"
                    + "<Relationship "
                    + "Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/footer\" "
                    + "Id=\"rIdF1\" Target=\"footer1.xml\" />";
            rels = rels.replace("</Relationships>", adds + "</Relationships>");
            entries.put(relsKey, rels.getBytes(StandardCharsets.UTF_8));
        }
        if (hasFirstPageParts && !rels.contains("rIdH2")) {
            String adds = "<Relationship "
                    + "Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/header\" "
                    + "Id=\"rIdH2\" Target=\"header2.xml\" />"
                    + "<Relationship "
                    + "Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/footer\" "
                    + "Id=\"rIdF2\" Target=\"footer2.xml\" />";
            rels = rels.replace("</Relationships>", adds + "</Relationships>");
            entries.put(relsKey, rels.getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * 空的页眉/页脚部件（封面页用——首页不同：封面不挂报告名页眉与「第 N 页」）。 
     *
     * @param root 根。
     * @return 返回处理结果。
     */
    static String emptyHeaderFooterXml(String root) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<w:" + root + " xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">"
                + "<w:p/></w:" + root + ">";
    }

    private static void addTocStyles(Map<String, byte[]> entries) {
        String stylesKey = "word/styles.xml";
        if (!entries.containsKey(stylesKey)) {
            return;
        }
        String styles = new String(entries.get(stylesKey), StandardCharsets.UTF_8);
        StringBuilder adds = new StringBuilder();
        for (int i = 1; i <= 3; i++) {
            if (!styles.contains("w:styleId=\"TOC" + i + "\"")) {
                adds.append("<w:style w:type=\"paragraph\" w:styleId=\"TOC").append(i).append("\">")
                        .append("<w:name w:val=\"toc ").append(i).append("\"/>")
                        .append("<w:basedOn w:val=\"Normal\"/><w:next w:val=\"Normal\"/>")
                        .append("<w:uiPriority w:val=\"39\"/><w:qFormat/>")
                        .append("<w:pPr><w:tabs><w:tab w:val=\"right\" w:leader=\"dot\" w:pos=\"9360\"/></w:tabs>")
                        .append("<w:ind w:left=\"").append((i - 1) * 240).append("\" w:hanging=\"0\"/>")
                        .append("<w:spacing w:before=\"60\" w:after=\"60\"/></w:pPr>")
                        .append("</w:style>");
            }
        }
        if (adds.length() > 0) {
            styles = styles.substring(0, styles.lastIndexOf("</w:styles>")) + adds + "</w:styles>";
            entries.put(stylesKey, styles.getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * 从 document.xml 抽目录条目：[bookmark 名, Heading 级别, 标题全文]。
     * 
     * <p>标题全文按 {@code <w:t>} 全量拼接——<b>必须跨 run</b>：Pandoc 把「1.1 企业基本情况」
     * 拆成编号 run（{@code 1.1 }）与正文 run（{@code 企业基本情况}）两个独立 {@code <w:r>}，
     * 只抓紧邻 {@code <w:t>} 会丢掉标题正文，目录变成「1.1 ……… 1」（2026-10-08 WPS 实测）。
     *
     * @param documentXml 文档XML。
     * @return 返回处理结果。
     */
    static List<String[]> extractTocEntries(String documentXml) {
        List<String[]> entries = new ArrayList<>();
        Matcher hm = HEADING_ENTRY.matcher(documentXml);
        while (hm.find()) {
            StringBuilder text = new StringBuilder();
            Matcher tm = WTEXT.matcher(hm.group(3));
            while (tm.find()) {
                text.append(tm.group(1));
            }
            entries.add(new String[]{hm.group(1), hm.group(2), text.toString().trim()});
        }
        return entries;
    }

    /**
     * 给超链接补 {@code w:history="1"}（Word 自产内链/外链都必带，Pandoc 不带）。
     * 
     * <p>⚠ 2026-10-08 实测：缺该属性时 WPS 解析异常——COM 读到的 {@code Address} 是垃圾值 {@code 'h'}
     * （带属性时是空串）。WPS GUI 的 Ctrl+点击优先拿 {@code Address} 当外链目标去打开 → 报"无法跳转"；
     * 而 COM 的 {@code Follow()} 走 {@code SubAddress}，所以程序化测试能跳，只有 GUI 失败。
     * 补上后 Address 恢复为空串，与 WPS/Word 自产文档一致。
     * 
     * <p>同日角标改直链原文，Pandoc 产的外链（{@code r:id} 无 {@code w:anchor}）也走本后处理——
     * 匹配面从「内链锚点」放宽到全部 {@code w:hyperlink}（Word 自产外链同样带 w:history）。
     *
     * @param xml XML。
     * @return 返回处理结果。
     */
    static String addHyperlinkHistory(String xml) {
        if (xml == null || xml.indexOf("w:hyperlink") < 0) {
            return xml;
        }
        return HYPERLINK_WITHOUT_HISTORY.matcher(xml)
                .replaceAll("<w:hyperlink$1 w:history=\"1\">");
    }

    /**
     * 角标补上标：把链接文本恰为 {@code [n]} 的外链 run 加上 {@code <w:vertAlign w:val="superscript"/>}。
     * 
     * <p>配合 {@link ReportSourceAppendix#toPandocSafe(String)}——角标 markdown 为躲开 Pandoc 的
     * 上标/脚注语法已降级为 {@code [\[n\]](URL)}，上标观感由本后处理补回（与 PDF 侧 flexmark
     * 上标扩展产出的 {@code <a href="URL"><sup>[n]</sup></a>} 同观感）。
     * 插入点在 {@code rPr} 末尾，满足 CT_RPr 定序（vertAlign 位于 rStyle/sz 等之后）。
     *
     * @param xml XML。
     * @return 返回处理结果。
     */
    static String addBadgeSuperscript(String xml) {
        if (xml == null || xml.indexOf("w:hyperlink") < 0) {
            return xml;
        }
        return BADGE_LINK.matcher(xml)
                .replaceAll("$1$2<w:vertAlign w:val=\"superscript\" />$3");
    }

    static void addUpdateFields(Map<String, byte[]> entries) {
        String settingsKey = "word/settings.xml";
        if (!entries.containsKey(settingsKey)) {
            return;
        }
        String settings = new String(entries.get(settingsKey), StandardCharsets.UTF_8);
        if (settings.contains("<w:updateFields")) {
            return;
        }
        String tag = "<w:updateFields w:val=\"true\"/>";
        // ⚠ w:settings 是**定序** schema（CT_Settings sequence）：w:updateFields 必须排在
        // rsids / compat / mathPr / themeFontLang / clrSchemeMapping / decimalSymbol / listSeparator
        // **之前**、savePreviewPicture 之后。旧实现追加到 </w:settings> 前是错的——
        // Word 宽松能容错，WPS 直接忽略 → 打开文档时目录页码不更新（2026-10-08 WPS 实测）。
        int at = settings.indexOf("<w:rsids");
        if (at < 0) {
            at = settings.indexOf("<w:compat");
        }
        if (at < 0) {
            at = settings.indexOf("<w:themeFontLang");
        }
        settings = (at >= 0)
                ? settings.substring(0, at) + tag + settings.substring(at)
                : settings.substring(0, settings.lastIndexOf("</w:settings>")) + tag + "</w:settings>";
        entries.put(settingsKey, settings.getBytes(StandardCharsets.UTF_8));
    }

    private static String xmlEscape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursively(c);
                }
            }
        }
        f.delete();
    }

    /**
     * 导出报告为 Markdown（.md），上传到 MinIO。
     * 
     * <p>封面：md 没有分页概念，只能在文件开头拼一段纯文本封面（标题 + 作者 + 日期 + 免责声明 +
     * 分隔线），正文从 `---` 之后开始——与 PDF/Word 的封面内容一致，只是没有分页。
     *
     * @param sessionId 会话ID。
     * @param markdown Markdown。
     * @param reportName 报告名称。
     * @param coverDate 封面日期。
     * @return 返回导出Markdown的结果。
     * @throws IOException 上传的 IO 异常。
     * @throws MinioException MinIO 上传异常。
     * @throws InvalidKeyException MinIO 鉴权签名异常。
     * @throws NoSuchAlgorithmException MinIO 签名算法异常。
     */
    public byte[] exportMarkdown(String sessionId, String markdown, String reportName,
            String coverDate) throws IOException, MinioException, InvalidKeyException, NoSuchAlgorithmException {
        byte[] mdBytes = (buildCoverMarkdown(reportName, coverDate) + markdown).getBytes(StandardCharsets.UTF_8);
        String objectName = "reports/" + (sessionId != null ? sessionId : "unknown")
                + "/report-" + System.currentTimeMillis() + ".md";
        try (InputStream is = new ByteArrayInputStream(mdBytes)) {
            minio.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectName)
                    .stream(is, mdBytes.length, -1)
                    .contentType("text/markdown; charset=UTF-8")
                    .build());
        }
        log.info("Report MD saved to MinIO: {}/{} ({} bytes)", bucket, objectName, mdBytes.length);
        return mdBytes;
    }

    /**
     * 将 Markdown 转出的 HTML 套入完整模板（中文字体 + 页脚页码 + 打印样式）。 
     *
     * @param bodyHtml 请求体HTML。
     * @return 返回处理结果。
     */
    private String wrapHtml(String bodyHtml) {
        return """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8"/>
<style>
  * { font-family: 'Noto Sans SC', 'Microsoft YaHei', serif; }
  body { margin: 50px 60px; font-size: 12pt; line-height: 1.8; color: #333; }
  h1 { font-size: 18pt; text-align: left; margin-bottom: 24px; border-bottom: 2px solid #1677ff; padding-bottom: 12px; }
  h2 { font-size: 15pt; text-align: left; margin-top: 28px; margin-bottom: 14px; border-bottom:
          1px solid #e8e8e8; padding-bottom: 6px; }
  h3 { font-size: 13pt; text-align: left; margin-top: 20px; }
  table { border-collapse: collapse; width: 100%; margin: 12px 0; font-size: 10pt; }
  th, td { border: 1px solid #ddd; padding: 6px 8px; text-align: left; }
  th { background: #f5f5f5; font-weight: 600; }
  blockquote { border-left: 3px solid #1677ff; padding-left: 12px; color: #666; margin: 12px 0; }
  code { background: #f5f5f5; padding: 1px 4px; border-radius: 3px; font-size: 10pt; }
  pre { background: #f5f5f5; padding: 12px; border-radius: 4px; overflow-x: auto; }
  /* 正文来源角标：6 号字（7.5pt）。链接样式不覆盖——默认蓝+下划线，与 Word 的 Hyperlink
   *  字符样式一致（2026-10-08 用户报障「PDF 角标没有高亮」；此前的 a.cite 去色规则移除） */
  sup { font-size: 7.5pt; line-height: 0; vertical-align: super; }
  /* 目录 */
  .toc { margin-bottom: 32px; page-break-after: always; }
  .toc h2 { border-bottom: 2px solid #1677ff; }
  .toc ul { list-style: none; padding: 0; }
  .toc li { padding: 4px 0; font-size: 13pt; border-bottom: 1px dotted #ddd; }
  /* 封面（2026-10-10）：报告名靠上、品牌色短横线、隔几行才是作者/日期；底部免责声明。
   * ⚠️ openhtmltopdf 不支持 flexbox —— 垂直位置只能用固定 padding-top / margin 估（页面高度百分比不可靠），
   *    部署后若位置不理想，调这三个数值即可。 */
  .cover { page-break-after: always; text-align: center; padding-top: 110px; }
  .cover-title { font-size: 26pt; font-weight: 700; color: #1f2d3d; line-height: 1.5; margin-bottom: 20px; }
  /* 短横线下方留出约 3 行空白——标题与作者不紧挨；2026-10-10 用户要求作者/日期再往下挪一些，
     避免中间大片空白（作者/日期落在页面约 55% 处）。 */
  .cover-rule { width: 72px; height: 3px; background: #1677ff; margin: 0 auto 320px auto; }
  .cover-meta { font-size: 12pt; color: #555; line-height: 2.2; }
  .cover-disclaimer { margin-top: 290px; padding-top: 10px; border-top: 1px solid #e8e8e8;
                      font-size: 9pt; color: #999; }
  @page { @bottom-center { content: "第 " counter(page) " 页"; font-size: 9pt; color: #999; font-family:
          'Noto Sans SC'; } }
  /* 封面页不显示页脚页码（首页 = 封面） */
  @page :first { @bottom-center { content: ""; } }
</style>
</head>
<body>
"""
                + bodyHtml + "\n</body>\n</html>";
    }

    /**
     * 从 Markdown 提取 # 标题生成目录 HTML。 
     *
     * @param markdown Markdown。
     * @return 返回处理结果。
     */
    private static String buildToc(String markdown) {
        StringBuilder sb = new StringBuilder();
        sb.append("<div class=\"toc\">\n<h2>目录</h2>\n<ul>\n");
        for (String line : markdown.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("# ") && !trimmed.startsWith("## ")) {
                // 剥掉标题尾部的显式锚点属性（`# 客户基本情况分析 {#ch1}` → `客户基本情况分析`），
                // 否则目录条目会带上 `{#ch1}` 字面（章节/参考文献标题都由 ReportSourceAppendix 打锚点）。
                String title = trimmed.substring(2).trim().replaceFirst("\\s*\\{[#.][^}]*\\}\\s*$", "");
                sb.append("<li>").append(escapeHtml(title)).append("</li>\n");
            }
        }
        sb.append("</ul>\n</div>\n");
        return sb.toString();
    }

    private static String escapeHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /**
     * XML 文本转义——报告名是自由文本，`&`/`<` 不转义会产出非法 XML（Word 报文档损坏）。 
     *
     * @param s 参数 s。
     * @return 返回处理结果。
     */
    static String escapeXml(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    /**
     * PDF 封面 HTML（纯函数直测锚）。 
     *
     * @param reportName 报告名称。
     * @param dateText 日期文本。
     * @return 返回构建封面HTML的结果。
     */
    static String buildCoverHtml(String reportName, String dateText) {
        String name = (reportName == null || reportName.isBlank()) ? "报告" : reportName;
        String date = dateText == null ? "" : dateText.trim();
        return "<div class=\"cover\">\n"
                + "  <div class=\"cover-title\">" + escapeHtml(name) + "</div>\n"
                + "  <div class=\"cover-rule\"></div>\n"
                + "  <div class=\"cover-meta\">\n"
                + "    <div>作者：" + escapeHtml(COVER_AUTHOR) + "</div>\n"
                + (date.isEmpty() ? "" : "    <div>日期：" + escapeHtml(date) + "</div>\n")
                + "  </div>\n"
                + "  <div class=\"cover-disclaimer\">" + escapeHtml(COVER_DISCLAIMER) + "</div>\n"
                + "</div>\n";
    }

    /**
     * Word 封面段落 XML（纯函数直测锚）：报告名（大字加粗）→ 作者 → 日期 → 免责声明，末尾一个分页符。
     * 全部用普通段落（无 Heading 样式、无书签）→ **不会被 Pandoc 的 TOC 域收录**。
     * 
     * <p>⚠️ <b>段前间距（twips）必须让整块控制在一页内</b>：Word 里段落靠 {@code w:spacing w:before}
     * 定位，累加超过一页可用高度就直接跨页（2026-10-10 用户实测「封面跨页」）。
     * 预算：A4 高 16838 − 上下页边距 2880 = 可用 13958 twips；
     * 固定开销 ≈ 四个段落的 pPrDefault {@code after=200}（800）+ 分页符段（476）+ 三行正文
     * （标题 26pt≈598、作者/日期 12pt≈276×2、声明 9pt≈207）≈ 2633。
     * 本方法三处 before 合计 9500 → 总高 ≈ 12100 twips，留约 13% 余量（标题换行到 3 行也放得下）。
     *
     * @param reportName 报告名称。
     * @param dateText 日期文本。
     * @return 返回构建封面XML的结果。
     */
    static String buildCoverXml(String reportName, String dateText) {
        String name = (reportName == null || reportName.isBlank()) ? "报告" : reportName;
        String date = dateText == null ? "" : dateText.trim();
        StringBuilder sb = new StringBuilder();
        // 报告名：居中、微软雅黑、26pt（w:sz 半磅值=52）、加粗
        sb.append(coverP("700", "52", true, "#1f2d3d", name));
        // 作者 / 日期：居中、12pt（24）、灰
        sb.append(coverP("4600", "24", false, "#555555", "作者：" + COVER_AUTHOR));
        if (!date.isEmpty()) {
            sb.append(coverP("0", "24", false, "#555555", "日期：" + date));
        }
        // 免责声明：居中、9pt（18）、浅灰
        sb.append(coverP("4200", "18", false, "#999999", COVER_DISCLAIMER));
        // 分页符：封面独占一页（w:br 是行内内容，必须包在 w:r 里）
        sb.append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>");
        return sb.toString();
    }

    /**
     * 封面用居中段落：beforeTwips=段前间距（twips），sz=字号（半磅值，26pt=52）。 
     *
     * @param beforeTwips 参数 beforeTwips。
     * @param sz 参数 sz。
     * @param isBold 加粗。
     * @param color 颜色。
     * @param text 文本。
     * @return 返回处理结果。
     */
    private static String coverP(String beforeTwips, String sz, boolean isBold, String color, String text) {
        return "<w:p><w:pPr><w:jc w:val=\"center\"/>"
                + "<w:spacing w:before=\"" + beforeTwips + "\" w:after=\"0\"/></w:pPr>"
                + "<w:r><w:rPr>"
                + "<w:rFonts w:ascii=\"Microsoft YaHei\" w:eastAsia=\"Microsoft YaHei\" w:hAnsi=\"Microsoft YaHei\"/>"
                + (isBold ? "<w:b/>" : "")
                + "<w:color w:val=\"" + color + "\"/>"
                + "<w:sz w:val=\"" + sz + "\"/><w:szCs w:val=\"" + sz + "\"/>"
                + "</w:rPr><w:t xml:space=\"preserve\">" + escapeXml(text) + "</w:t></w:r></w:p>";
    }

    /**
     * Markdown 封面（纯文本版，md 无分页概念）。 
     *
     * @param reportName 报告名称。
     * @param dateText 日期文本。
     * @return 返回构建封面Markdown的结果。
     */
    static String buildCoverMarkdown(String reportName, String dateText) {
        String name = (reportName == null || reportName.isBlank()) ? "报告" : reportName;
        String date = dateText == null ? "" : dateText.trim();
        return "# " + name + "\n\n"
                + "作者：" + COVER_AUTHOR + "\n"
                + (date.isEmpty() ? "" : "日期：" + date + "\n")
                + "\n> " + COVER_DISCLAIMER + "\n\n---\n\n";
    }

    /**
     * HTML → PDF（openhtmltopdf + PDFBox）。字体通过 useFont() 注册，每次调用创建新 stream。 
     *
     * @param html HTML。
     * @return 返回处理结果。
     * @throws IOException 渲染输出的 IO 异常。
     */
    private byte[] htmlToPdf(String html) throws IOException {
        try (ByteArrayOutputStream os = new ByteArrayOutputStream()) {
            PdfRendererBuilder builder = new PdfRendererBuilder();

            // 注册中文字体（Noto Sans SC，TTF 格式，openhtmltopdf 不支持 TTC）
            builder.useFont(() -> {
                InputStream s = getClass().getClassLoader().getResourceAsStream("fonts/NotoSansSC.ttf");
                if (s == null) {
                    log.warn("NotoSansSC.ttf not found in classpath");
                }
                return s;
            }, "Noto Sans SC");

            builder.withHtmlContent(html, null);
            builder.toStream(os);
            builder.run();
            return os.toByteArray();
        }
    }
}
