/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents.edit;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;

import org.apache.pdfbox.io.MemoryUsageSetting;
import org.apache.pdfbox.multipdf.PDFMergerUtility;
import org.apache.pdfbox.multipdf.Splitter;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState;
import org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm;
import org.apache.pdfbox.pdmodel.interactive.form.PDCheckBox;
import org.apache.pdfbox.pdmodel.interactive.form.PDField;
import org.apache.pdfbox.pdmodel.interactive.form.PDTextField;
import org.apache.pdfbox.util.Matrix;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Overlay-only PDF editing: watermark, page numbers, extract, merge and form fill.
 *
 * <p>Reflow-style body editing is technically impossible for PDF and is rejected at
 * the contract level. The source file is never modified; results are written to a
 * new version path. Encrypted documents are rejected explicitly because phase one
 * neither decrypts nor re-encrypts. Non-ASCII overlay text requires an explicit
 * TTF font path; no font is bundled in phase one.</p>
 *
 * @since 0.1.3
 */
public final class PdfOverlayEditor {
    private static final float DEFAULT_WATERMARK_SIZE = 36f;
    private static final float DEFAULT_WATERMARK_OPACITY = 0.25f;
    private static final float DEFAULT_WATERMARK_DEGREES = 45f;
    private static final float DEFAULT_PAGE_NUMBER_SIZE = 10f;
    private static final float PAGE_NUMBER_MARGIN = 24f;
    private static final float WIDTH_PER_MILLE = 1000f;

    /**
     * Static overlay-only PDF editor; instantiation is not meaningful.
     */
    private PdfOverlayEditor() {
    }

    /**
     * Apply overlay operations to a PDF and write the new version.
     *
     * @param source original PDF, stays untouched
     * @param target new version output path
     * @param ops    operation list; extract or merge must be the only operation
     * @return edit facts per applied operation
     * @throws ImageMaterialException with a structured reason on invalid operations
     */
    public static Map<String, Object> edit(Path source, Path target, List<Map<String, Object>> ops)
            throws ImageMaterialException {
        if (ops == null || ops.isEmpty()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit", "ops 不能为空");
        }
        boolean hasPageSetOp = ops.stream().anyMatch(op -> isPageSetOp(String.valueOf(op.get("op"))));
        if (hasPageSetOp && ops.size() > 1) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit", "extract/merge 改变页面集合，必须单独一次调用");
        }
        if (ops.stream().anyMatch(op -> "merge".equals(String.valueOf(op.get("op"))))) {
            return merge(source, target, ops.get(0));
        }
        return editInPlace(source, target, ops);
    }

    /**
     * Tell whether an operation rebuilds the page set instead of overlaying.
     *
     * @param op operation discriminator
     * @return true for extract and merge
     */
    private static boolean isPageSetOp(String op) {
        return "extract".equals(op) || "merge".equals(op);
    }

    /**
     * Load, overlay and save a new PDF version.
     *
     * @param source original PDF
     * @param target output path
     * @param ops    overlay or extract operations
     * @return edit facts
     * @throws ImageMaterialException with a structured reason on any failure
     */
    private static Map<String, Object> editInPlace(Path source, Path target, List<Map<String, Object>> ops)
            throws ImageMaterialException {
        List<Map<String, Object>> applied = new ArrayList<>();
        try (PDDocument doc = PDDocument.load(source.toFile())) {
            if (doc.isEncrypted()) {
                throw new ImageMaterialException(MaterialReasons.FILE_ENCRYPTED, "edit", "加密 PDF 一期不做修改（不解密不重加密）");
            }
            boolean isSavedByExtract = false;
            for (Map<String, Object> op : ops) {
                String type = String.valueOf(op.get("op"));
                switch (type) {
                    case "watermark" -> applied.add(watermark(doc, op));
                    case "page_number" -> applied.add(pageNumbers(doc, op));
                    case "fill_form" -> applied.add(fillForm(doc, op));
                    case "extract" -> {
                        extract(doc, op, target);
                        applied.add(Map.of("op", "extract", "target", target.toString()));
                        isSavedByExtract = true;
                    }
                    default -> throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit",
                            "不支持的 pdf 操作: " + type + "（一期仅叠加式: watermark/page_number/extract/merge/fill_form；正文重排不可行）");
                }
            }
            if (!isSavedByExtract) {
                doc.save(target.toFile());
            }
        } catch (InvalidPasswordException ex) {
            throw new ImageMaterialException(MaterialReasons.FILE_ENCRYPTED, "edit",
                    "加密 PDF 一期不做修改（需要用户口令）: " + ex.getMessage(), ex);
        } catch (IOException | RuntimeException ex) {
            throw new ImageMaterialException(MaterialReasons.FILE_INVALID, "edit", "PDF 编辑失败: " + ex.getMessage(), ex);
        }
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("applied", applied);
        facts.put("saveMode", "pdfbox-copy");
        facts.put("note", "叠加式编辑：原内容流保留，仅追加页面内容；原文件不变，产物为新版本");
        return facts;
    }

    /**
     * Merge the source with additional inputs into a new document.
     *
     * @param source first input PDF
     * @param target output path
     * @param op     operation map with optional additional inputs
     * @return merge facts
     * @throws ImageMaterialException with a structured reason on any failure
     */
    private static Map<String, Object> merge(Path source, Path target, Map<String, Object> op)
            throws ImageMaterialException {
        PDFMergerUtility merger = new PDFMergerUtility();
        int inputs = 1;
        try {
            merger.addSource(source.toFile());
            if (op.get("inputs") instanceof List<?> list) {
                for (Object element : list) {
                    Path extra = Paths.get(String.valueOf(element));
                    if (!Files.isRegularFile(extra)) {
                        throw new ImageMaterialException(MaterialReasons.FILE_INVALID, "edit", "merge 输入不存在: " + extra);
                    }
                    merger.addSource(extra.toFile());
                    inputs++;
                }
            }
            merger.setDestinationFileName(target.toString());
            merger.mergeDocuments(MemoryUsageSetting.setupMainMemoryOnly());
        } catch (IOException ex) {
            throw new ImageMaterialException(MaterialReasons.FILE_INVALID, "edit", "PDF 合并失败: " + ex.getMessage(), ex);
        }
        return Map.of("op", "merge", "inputs", inputs, "target", target.toString());
    }

    /**
     * Apply one text watermark to a page range.
     *
     * @param doc loaded document
     * @param op  operation parameters
     * @return applied facts
     * @throws ImageMaterialException with a structured reason on invalid parameters
     */
    private static Map<String, Object> watermark(PDDocument doc, Map<String, Object> op) throws ImageMaterialException {
        String text = requireText(op, "text");
        requireAsciiOrFont(text, op.get("fontPath"));
        float fontSize = floatOr(op, "fontSize", DEFAULT_WATERMARK_SIZE);
        float opacity = floatOr(op, "opacity", DEFAULT_WATERMARK_OPACITY);
        float degrees = floatOr(op, "degrees", DEFAULT_WATERMARK_DEGREES);
        int[] pages = pageTargets(doc, op);
        try {
            WatermarkSpec spec = new WatermarkSpec(text, resolveFont(doc, op), fontSize, opacity, degrees,
                    parseColor(String.valueOf(op.getOrDefault("color", "888888"))));
            for (int page : pages) {
                stampWatermark(doc, page, spec);
            }
        } catch (IOException | RuntimeException ex) {
            throw new ImageMaterialException(MaterialReasons.IMAGE_PROCESS_FAILED, "edit", "水印失败: " + ex.getMessage(),
                    ex);
        }
        return Map.of("op", "watermark", "pages", pages.length, "opacity", opacity);
    }

    /**
     * Bundled watermark stamping parameters.
     *
     * @param text     watermark text, ASCII or font-backed
     * @param font     resolved overlay font
     * @param fontSize font size in points
     * @param opacity  alpha in (0, 1]
     * @param degrees  counter-clockwise rotation degrees
     * @param rgb      non-stroking color components
     */
    private record WatermarkSpec(String text, PDFont font, float fontSize, float opacity, float degrees, float[] rgb) {
    }

    /**
     * Stamp one page with the rotated watermark text.
     *
     * @param doc  loaded document
     * @param page zero based page index
     * @param spec bundled stamping parameters
     * @throws IOException when the content stream cannot be written
     */
    private static void stampWatermark(PDDocument doc, int page, WatermarkSpec spec) throws IOException {
        PDPage target = doc.getPage(page);
        try (PDPageContentStream cs = new PDPageContentStream(doc, target, PDPageContentStream.AppendMode.APPEND, true,
                true)) {
            if (spec.opacity() < 1f) {
                PDExtendedGraphicsState state = new PDExtendedGraphicsState();
                state.setNonStrokingAlphaConstant(spec.opacity());
                cs.setGraphicsStateParameters(state);
            }
            float[] rgb = spec.rgb();
            cs.setNonStrokingColor(rgb[0], rgb[1], rgb[2]);
            PDFont font = spec.font();
            float fontSize = spec.fontSize();
            float textWidth = font.getStringWidth(spec.text()) / WIDTH_PER_MILLE * fontSize;
            double radians = Math.toRadians(spec.degrees());
            PDRectangle box = target.getMediaBox();
            float tx = BigDecimal.valueOf(box.getWidth()).divide(BigDecimal.valueOf(2L))
                    .subtract(BigDecimal.valueOf(textWidth).divide(BigDecimal.valueOf(2L))
                            .multiply(BigDecimal.valueOf(Math.cos(radians))))
                    .floatValue();
            float ty = BigDecimal.valueOf(box.getHeight()).divide(BigDecimal.valueOf(2L))
                    .subtract(BigDecimal.valueOf(textWidth).divide(BigDecimal.valueOf(2L))
                            .multiply(BigDecimal.valueOf(Math.sin(radians))))
                    .floatValue();
            cs.beginText();
            cs.setFont(font, fontSize);
            cs.setTextMatrix(Matrix.getRotateInstance(radians, tx, ty));
            cs.showText(spec.text());
            cs.endText();
        }
    }

    /**
     * Append page numbers to a page range.
     *
     * @param doc loaded document
     * @param op  operation parameters
     * @return applied facts
     * @throws ImageMaterialException with a structured reason on invalid parameters
     */
    private static Map<String, Object> pageNumbers(PDDocument doc, Map<String, Object> op)
            throws ImageMaterialException {
        String format = String.valueOf(op.getOrDefault("format", "{n} / {N}"));
        if (!isAscii(format)) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit",
                    "页码格式含非 ASCII 字符，一期仅支持 ASCII 页码（字体随包分发待法务确认）");
        }
        float fontSize = floatOr(op, "fontSize", DEFAULT_PAGE_NUMBER_SIZE);
        int[] pages = pageTargets(doc, op);
        int total = doc.getNumberOfPages();
        try {
            for (int page : pages) {
                String text = format.replace("{n}", String.valueOf(page + 1)).replace("{N}", String.valueOf(total));
                stampPageNumber(doc, page, text, fontSize);
            }
        } catch (IOException | RuntimeException ex) {
            throw new ImageMaterialException(MaterialReasons.IMAGE_PROCESS_FAILED, "edit", "页码失败: " + ex.getMessage(),
                    ex);
        }
        return Map.of("op", "page_number", "pages", pages.length, "format", format);
    }

    /**
     * Stamp one centered footer page number.
     *
     * @param doc      loaded document
     * @param page     zero based page index
     * @param text     rendered page number text
     * @param fontSize font size in points
     * @throws IOException when the content stream cannot be written
     */
    private static void stampPageNumber(PDDocument doc, int page, String text, float fontSize) throws IOException {
        PDPage target = doc.getPage(page);
        PDRectangle box = target.getMediaBox();
        try (PDPageContentStream cs = new PDPageContentStream(doc, target, PDPageContentStream.AppendMode.APPEND, true,
                true)) {
            float textWidth = PDType1Font.HELVETICA.getStringWidth(text) / WIDTH_PER_MILLE * fontSize;
            cs.beginText();
            cs.setFont(PDType1Font.HELVETICA, fontSize);
            cs.newLineAtOffset((box.getWidth() - textWidth) / 2f, PAGE_NUMBER_MARGIN);
            cs.showText(text);
            cs.endText();
        }
    }

    /**
     * Fill AcroForm text and checkbox fields.
     *
     * @param doc loaded document
     * @param op  operation parameters with a values map
     * @return applied facts
     * @throws ImageMaterialException with a structured reason on missing fields
     */
    private static Map<String, Object> fillForm(PDDocument doc, Map<String, Object> op) throws ImageMaterialException {
        PDAcroForm form = doc.getDocumentCatalog().getAcroForm();
        if (form == null) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit", "PDF 无 AcroForm 表单");
        }
        if (!(op.get("values") instanceof Map<?, ?> values) || values.isEmpty()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit", "values 不能为空");
        }
        List<String> missing = new ArrayList<>();
        int filled = 0;
        for (Map.Entry<?, ?> entry : values.entrySet()) {
            String name = String.valueOf(entry.getKey());
            PDField field = form.getField(name);
            if (field == null) {
                missing.add(name);
                continue;
            }
            setFieldValue(field, name, entry.getValue());
            filled++;
        }
        if (!missing.isEmpty()) {
            List<String> available = new ArrayList<>();
            for (PDField field : form.getFields()) {
                available.add(field.getFullyQualifiedName());
            }
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit",
                    "表单字段不存在: " + missing + ", 可用字段: " + available);
        }
        return Map.of("op", "fill_form", "filled", filled);
    }

    /**
     * Set one form field value by type.
     *
     * @param field target field
     * @param name  field name for errors
     * @param value value object
     * @throws ImageMaterialException with {@code OPERATION_UNSUPPORTED} for other field types
     */
    private static void setFieldValue(PDField field, String name, Object value) throws ImageMaterialException {
        try {
            if (field instanceof PDTextField textField) {
                String text = String.valueOf(value);
                if (!isAscii(text)) {
                    throw new ImageMaterialException(MaterialReasons.OPERATION_UNSUPPORTED, "edit",
                            "非 ASCII 表单值一期不支持：默认外观字体无 CJK 字形，需嵌入字体，属二期范围（字段 " + name + "）");
                }
                textField.setValue(text);
            } else if (field instanceof PDCheckBox checkBox) {
                if (Boolean.parseBoolean(String.valueOf(value))) {
                    checkBox.check();
                } else {
                    checkBox.unCheck();
                }
            } else {
                throw new ImageMaterialException(MaterialReasons.OPERATION_UNSUPPORTED, "edit",
                        "字段类型一期仅支持文本与复选框: " + name + " (" + field.getClass().getSimpleName() + ")");
            }
        } catch (IOException ex) {
            throw new ImageMaterialException(MaterialReasons.IMAGE_PROCESS_FAILED, "edit",
                    "字段写入失败: " + name + ": " + ex.getMessage(), ex);
        }
    }

    /**
     * Extract an inclusive page range into the target document.
     *
     * @param doc    loaded source document
     * @param op     operation parameters with a pages range
     * @param target output path
     * @throws ImageMaterialException with a structured reason on any failure
     */
    private static void extract(PDDocument doc, Map<String, Object> op, Path target) throws ImageMaterialException {
        int[] pages = pageTargets(doc, op);
        Splitter splitter = new Splitter();
        splitter.setStartPage(pages[0] + 1);
        splitter.setEndPage(pages[pages.length - 1] + 1);
        try {
            List<PDDocument> parts = splitter.split(doc);
            try (PDDocument part = parts.get(0)) {
                part.save(target.toFile());
            }
            for (int i = 1; i < parts.size(); i++) {
                parts.get(i).close();
            }
        } catch (IOException | RuntimeException ex) {
            throw new ImageMaterialException(MaterialReasons.FILE_INVALID, "edit", "PDF 抽页失败: " + ex.getMessage(), ex);
        }
    }

    /**
     * Resolve the zero based page indexes targeted by an operation.
     *
     * @param doc loaded document
     * @param op  operation parameters with an optional pages range
     * @return contiguous page indexes
     * @throws ImageMaterialException with {@code CONTENT_INVALID} on a malformed range
     */
    private static int[] pageTargets(PDDocument doc, Map<String, Object> op) throws ImageMaterialException {
        int total = doc.getNumberOfPages();
        Object raw = op.get("pages");
        if (raw == null) {
            int[] all = new int[total];
            for (int i = 0; i < total; i++) {
                all[i] = i;
            }
            return all;
        }
        if (!(raw instanceof List<?> list) || list.size() != 2) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit",
                    "pages 必须是 [start, end]（1 开始，含端点）");
        }
        int start = Integer.parseInt(String.valueOf(list.get(0)).trim());
        int end = Integer.parseInt(String.valueOf(list.get(1)).trim());
        if (start < 1 || end < start || end > total) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit",
                    "pages 范围非法: [" + start + "," + end + "], 总页数 " + total);
        }
        int[] pages = new int[end - start + 1];
        for (int i = 0; i < pages.length; i++) {
            pages[i] = start - 1 + i;
        }
        return pages;
    }

    /**
     * Resolve the overlay font, loading a TTF when provided.
     *
     * @param doc loaded document owning the font resource
     * @param op  operation parameters
     * @return the resolved font
     * @throws IOException when the font file cannot be loaded
     * @throws ImageMaterialException with {@code CONTENT_INVALID} when the path is missing
     */
    private static org.apache.pdfbox.pdmodel.font.PDFont resolveFont(PDDocument doc, Map<String, Object> op)
            throws IOException, ImageMaterialException {
        Object raw = op.get("fontPath");
        if (raw == null) {
            return PDType1Font.HELVETICA_BOLD;
        }
        Path fontPath = Paths.get(String.valueOf(raw));
        if (!Files.isRegularFile(fontPath)) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit", "字体文件不存在: " + fontPath);
        }
        return PDType0Font.load(doc, new File(fontPath.toString()));
    }

    /**
     * Enforce the ASCII-or-explicit-font rule for overlay text.
     *
     * @param text     overlay text
     * @param fontPath optional font path parameter
     * @throws ImageMaterialException with {@code CONTENT_INVALID} when non-ASCII lacks a font
     */
    private static void requireAsciiOrFont(String text, Object fontPath) throws ImageMaterialException {
        if (!isAscii(text) && fontPath == null) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit",
                    "非 ASCII 叠加文本必须显式 fontPath（TTF，OFL 字体随包分发待法务确认，一期不内置）");
        }
    }

    /**
     * Tell whether a string is pure ASCII.
     *
     * @param text text to check
     * @return true when every character is below 128
     */
    private static boolean isAscii(String text) {
        return text.chars().allMatch(c -> c < 128);
    }

    /**
     * Read a mandatory non-blank text parameter.
     *
     * @param op  operation parameters
     * @param key parameter name
     * @return the trimmed text
     * @throws ImageMaterialException with {@code CONTENT_INVALID} when absent or blank
     */
    private static String requireText(Map<String, Object> op, String key) throws ImageMaterialException {
        Object raw = op.get(key);
        String value = raw == null ? "" : String.valueOf(raw).trim();
        if (value.isEmpty()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit", key + " 不能为空");
        }
        return value;
    }

    /**
     * Read a float parameter with a default.
     *
     * @param op           operation parameters
     * @param key          parameter name
     * @param defaultValue fallback
     * @return the effective value
     * @throws ImageMaterialException with {@code CONTENT_INVALID} when not a number
     */
    private static float floatOr(Map<String, Object> op, String key, float defaultValue) throws ImageMaterialException {
        Object raw = op.get(key);
        if (raw == null) {
            return defaultValue;
        }
        if (raw instanceof Number number) {
            return number.floatValue();
        }
        try {
            return Float.parseFloat(String.valueOf(raw).trim());
        } catch (NumberFormatException ex) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit", key + " 必须是数字, 实际: " + raw, ex);
        }
    }

    /**
     * Parse a hex color string into float RGB components.
     *
     * @param hex color like {@code 888888} or {@code #888888}
     * @return three components in [0, 1]
     * @throws ImageMaterialException with {@code CONTENT_INVALID} on malformed input
     */
    private static float[] parseColor(String hex) throws ImageMaterialException {
        String value = hex.startsWith("#") ? hex.substring(1) : hex;
        if (value.length() != 6) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit", "color 必须是 6 位十六进制: " + hex);
        }
        try {
            int rgb = Integer.parseInt(value, 16);
            return new float[]{((rgb >> 16) & 0xFF) / 255f, ((rgb >> 8) & 0xFF) / 255f, (rgb & 0xFF) / 255f};
        } catch (NumberFormatException ex) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "edit", "color 必须是 6 位十六进制: " + hex, ex);
        }
    }
}
