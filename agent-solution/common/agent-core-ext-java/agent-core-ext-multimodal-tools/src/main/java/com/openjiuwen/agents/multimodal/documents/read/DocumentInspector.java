/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents.read;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;
import com.openjiuwen.agents.multimodal.documents.DocumentFormats;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.poi.EncryptedDocumentException;
import org.apache.poi.hslf.usermodel.HSLFSlideShow;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.extractor.WordExtractor;
import org.apache.poi.openxml4j.exceptions.InvalidFormatException;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackageAccess;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Document inspection facts: format, structure, version and supported operations.
 *
 * <p>Page counts are reported only when they are true facts (PDF, presentations);
 * layout-dependent pagination reports unavailable with the reason. Encrypted files
 * are reported as facts instead of failing the inspection.</p>
 *
 * @since 0.1.3
 */
public final class DocumentInspector {
    private static final String PHASE_TWO_HINT = "二期脚本轨道提供（L2 §4.5.2），一期显式 OPERATION_UNSUPPORTED";

    /**
     * Static inspection facade; instantiation is not meaningful.
     */
    private DocumentInspector() {
    }

    /**
     * Inspect one document file.
     *
     * @param file      existing document file
     * @param detection format detection outcome
     * @return inspection facts including the supported operation surface
     * @throws ImageMaterialException with {@code FORMAT_UNSUPPORTED} for unknown or WPS formats,
     *         {@code FILE_INVALID} when the container cannot be parsed
     */
    public static Map<String, Object> inspect(Path file, DocumentFormats.Detection detection)
            throws ImageMaterialException {
        DocumentFormats format = detection.format();
        if (format == DocumentFormats.UNKNOWN || format.isWpsNative()) {
            throw new ImageMaterialException(MaterialReasons.FORMAT_UNSUPPORTED, "inspect",
                    unsupportedHint(format) + ": " + file.getFileName());
        }
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("format", format.name());
        facts.put("detectedBy", detection.detail());
        facts.put("encrypted", detection.isEncrypted());
        try {
            facts.put("sizeBytes", Files.size(file));
        } catch (IOException ex) {
            throw new ImageMaterialException(MaterialReasons.FILE_INVALID, "inspect", ex.getMessage(), ex);
        }
        if (!detection.isEncrypted()) {
            facts.put("structure", structure(file, format));
        } else {
            facts.put("structureReason", "加密容器，一期不做解密，无法探查内部结构");
        }
        facts.put("supportedOperations", supportedOperations(format, detection.isEncrypted()));
        facts.put("unsupportedOperations", unsupportedOperations(format));
        return facts;
    }

    /**
     * Build the explicit hint for unsupported formats.
     *
     * @param format detected format
     * @return hint text
     */
    private static String unsupportedHint(DocumentFormats format) {
        return format.isWpsNative()
                ? "WPS 原生格式一期不支持：无开源 Java 库，需二期经 LibreOffice 受控转换（产物为新版本文件）"
                : "格式不识别；纯文本/CSV 请改用 read_file 工具";
    }

    /**
     * Read the structure facts of one supported format.
     *
     * @param file   document file
     * @param format detected format
     * @return structure facts
     * @throws ImageMaterialException with {@code FILE_INVALID} when parsing fails
     */
    private static Map<String, Object> structure(Path file, DocumentFormats format) throws ImageMaterialException {
        try {
            return switch (format) {
                case DOCX -> structureDocx(file);
                case XLSX, XLSM -> structureWorkbook(file, true);
                case XLS -> structureWorkbook(file, false);
                case DOC -> structureDoc(file);
                case PPTX -> structurePptx(file);
                case PPT -> structurePpt(file);
                case PDF -> structurePdf(file);
                default -> Map.of();
            };
        } catch (EncryptedDocumentException | InvalidPasswordException ex) {
            throw new ImageMaterialException(MaterialReasons.FILE_ENCRYPTED, "inspect",
                    "文档已加密，一期不做解密: " + ex.getMessage(), ex);
        } catch (IOException | InvalidFormatException | RuntimeException ex) {
            throw new ImageMaterialException(MaterialReasons.FILE_INVALID, "inspect",
                    "结构探查失败（可能损坏）: " + ex.getMessage(), ex);
        }
    }

    /**
     * Inspect docx structure.
     *
     * @param file document file
     * @return structure facts
     * @throws IOException when opening fails
     * @throws InvalidFormatException when the OOXML container cannot be parsed
     */
    private static Map<String, Object> structureDocx(Path file) throws IOException, InvalidFormatException {
        try (OPCPackage pkg = OPCPackage.open(file.toFile(), PackageAccess.READ);
                XWPFDocument doc = new XWPFDocument(pkg)) {
            Map<String, Object> structure = new LinkedHashMap<>();
            structure.put("paragraphCount", doc.getParagraphs().size());
            structure.put("tableCount", doc.getTables().size());
            structure.put("pagesAvailable", false);
            structure.put("pagesReason", "无布局引擎，Word 页码不稳定；分页属二期渲染轨道");
            return structure;
        }
    }

    /**
     * Inspect workbook structure.
     *
     * @param file    workbook file
     * @param isOoxml true for XSSF
     * @return structure facts
     * @throws IOException when opening fails
     * @throws InvalidFormatException when the OOXML container cannot be parsed
     */
    private static Map<String, Object> structureWorkbook(Path file, boolean isOoxml)
            throws IOException, InvalidFormatException {
        try (Workbook workbook = openWorkbook(file, isOoxml)) {
            List<Map<String, Object>> sheets = new ArrayList<>();
            for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
                Sheet sheet = workbook.getSheetAt(i);
                Map<String, Object> fact = new LinkedHashMap<>();
                fact.put("name", sheet.getSheetName());
                fact.put("firstRow", sheet.getFirstRowNum() + 1);
                fact.put("lastRow", sheet.getLastRowNum() + 1);
                sheets.add(fact);
            }
            Map<String, Object> structure = new LinkedHashMap<>();
            structure.put("sheets", sheets);
            return structure;
        }
    }

    /**
     * Open a workbook read-only per container type.
     *
     * @param file    workbook file
     * @param isOoxml true for XSSF
     * @return the opened workbook
     * @throws IOException            when opening fails
     * @throws InvalidFormatException when the OOXML package is malformed
     */
    private static Workbook openWorkbook(Path file, boolean isOoxml) throws IOException, InvalidFormatException {
        if (isOoxml) {
            return new XSSFWorkbook(OPCPackage.open(file.toFile(), PackageAccess.READ));
        }
        return new HSSFWorkbook(new POIFSFileSystem(file.toFile(), true));
    }

    /**
     * Inspect legacy doc structure.
     *
     * @param file document file
     * @return structure facts
     * @throws IOException when opening fails
     */
    private static Map<String, Object> structureDoc(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file);
                HWPFDocument doc = new HWPFDocument(in);
                WordExtractor extractor = new WordExtractor(doc)) {
            Map<String, Object> structure = new LinkedHashMap<>();
            structure.put("paragraphCount", extractor.getParagraphText().length);
            structure.put("editNote", ".doc 一期只读");
            return structure;
        }
    }

    /**
     * Inspect pptx structure.
     *
     * @param file presentation file
     * @return structure facts
     * @throws IOException when opening fails
     * @throws InvalidFormatException when the OOXML container cannot be parsed
     */
    private static Map<String, Object> structurePptx(Path file) throws IOException, InvalidFormatException {
        try (OPCPackage pkg = OPCPackage.open(file.toFile(), PackageAccess.READ);
                XMLSlideShow show = new XMLSlideShow(pkg)) {
            return Map.of("slideCount", show.getSlides().size());
        }
    }

    /**
     * Inspect legacy ppt structure.
     *
     * @param file presentation file
     * @return structure facts
     * @throws IOException when opening fails
     */
    private static Map<String, Object> structurePpt(Path file) throws IOException {
        try (POIFSFileSystem fs = new POIFSFileSystem(file.toFile(), true);
                HSLFSlideShow show = new HSLFSlideShow(fs)) {
            return Map.of("slideCount", show.getSlides().size());
        }
    }

    /**
     * Inspect PDF structure.
     *
     * @param file PDF file
     * @return structure facts
     * @throws IOException when loading fails
     */
    private static Map<String, Object> structurePdf(Path file) throws IOException {
        try (PDDocument doc = PDDocument.load(file.toFile())) {
            Map<String, Object> structure = new LinkedHashMap<>();
            structure.put("pageCount", doc.getNumberOfPages());
            structure.put("pagesAvailable", true);
            structure.put("encryptedFlag", doc.isEncrypted());
            return structure;
        }
    }

    /**
     * List the phase one supported operations of a format.
     *
     * @param format      detected format
     * @param isEncrypted encryption marker
     * @return operation names
     */
    private static List<String> supportedOperations(DocumentFormats format, boolean isEncrypted) {
        if (isEncrypted) {
            return List.of();
        }
        List<String> operations = new ArrayList<>(List.of("inspect", "read", "search"));
        Map<String, String> editOperations = Map.of("fidelity-zip", "edit_text(fidelity)", "sheet", "sheet_edit",
                "pdf-overlay", "pdf_edit(overlay-only)", "legacy-rewrite", "edit_text(full-rewrite)");
        String editOperation = editOperations.get(format.editFamily());
        if (editOperation != null) {
            operations.add(editOperation);
        }
        return operations;
    }

    /**
     * List the operations explicitly not provided in phase one.
     *
     * @param format detected format
     * @return unsupported operation facts with reasons
     */
    private static List<Map<String, Object>> unsupportedOperations(DocumentFormats format) {
        List<Map<String, Object>> unsupported = new ArrayList<>();
        unsupported.add(Map.of("operation", "render", "reason", PHASE_TWO_HINT));
        unsupported.add(Map.of("operation", "query/recalculate", "reason", "大表 SQL 与公式完整重算属二期；一期公式按缓存值读取"));
        unsupported.add(Map.of("operation", "create", "reason", "新文件生成属后续批次（设计已就绪）"));
        if (format == DocumentFormats.DOC) {
            unsupported.add(Map.of("operation", "edit", "reason", ".doc 一期只读（HWPF 写支持不完整）；转 .docx 编辑属二期"));
        }
        if (format == DocumentFormats.PDF) {
            unsupported
                    .add(Map.of("operation", "edit(reflow)", "reason", "PDF 正文重排式编辑技术不可行；一期仅叠加式（水印/页码/合并/拆分/抽页/表单）"));
            unsupported.add(Map.of("operation", "read(tables)", "reason",
                    "PDF 表格提取一期不提供（未引入表格识别依赖）；二期经 render 转图片后交观察/OCR 处理"));
        }
        return unsupported;
    }
}
