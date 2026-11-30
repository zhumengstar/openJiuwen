/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents.read;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;
import com.openjiuwen.agents.multimodal.documents.DocumentFormats;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.EncryptedDocumentException;
import org.apache.poi.hslf.usermodel.HSLFShape;
import org.apache.poi.hslf.usermodel.HSLFSlide;
import org.apache.poi.hslf.usermodel.HSLFSlideShow;
import org.apache.poi.hslf.usermodel.HSLFTextShape;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hwpf.extractor.WordExtractor;
import org.apache.poi.openxml4j.exceptions.InvalidFormatException;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackageAccess;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFPictureShape;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Range-based document readers producing structured facts for the tools.
 *
 * <p>Every reader reports what it actually covered: read ranges, unread ranges,
 * unrecognized ranges (for example scanned PDF pages without a text layer) and
 * truncated ranges with the limiting budget. Page numbers of layout-based formats
 * are reported unavailable with the reason instead of being guessed.</p>
 *
 * @since 0.1.3
 */
public final class DocumentReaders {
    /** Default cap of paragraph/slide/shape items per read call. */
    public static final int DEFAULT_MAX_ITEMS = 500;

    /** Default cap of spreadsheet rows per read call. */
    public static final int DEFAULT_MAX_ROWS = 1000;

    /** Default cap of PDF pages per read call. */
    public static final int DEFAULT_MAX_PAGES = 50;

    /**
     * Static reader facade; instantiation is not meaningful.
     */
    private DocumentReaders() {
    }

    /**
     * Read a document range according to its detected format.
     *
     * @param file      existing document file
     * @param detection format detection outcome
     * @param options   range and budget options from the tool layer
     * @return structured content facts
     * @throws ImageMaterialException with a structured reason on any failure
     */
    public static Map<String, Object> read(Path file, DocumentFormats.Detection detection, Map<String, Object> options)
            throws ImageMaterialException {
        if (detection.isEncrypted()) {
            throw new ImageMaterialException(MaterialReasons.FILE_ENCRYPTED, "read",
                    "文档已加密，一期不做解密: " + file.getFileName());
        }
        DocumentFormats format = detection.format();
        if (!format.isReadSupported()) {
            throw unsupportedFormat(format, file);
        }
        try {
            return switch (format) {
                case DOCX -> readDocx(file, options);
                case XLSX, XLSM -> readWorkbook(file, options, true);
                case XLS -> readWorkbook(file, options, false);
                case DOC -> readDoc(file, options);
                case PPTX -> readPptx(file, options);
                case PPT -> readPpt(file, options);
                case PDF -> readPdf(file, options);
                default -> throw unsupportedFormat(format, file);
            };
        } catch (ImageMaterialException ex) {
            throw ex;
        } catch (EncryptedDocumentException | InvalidPasswordException ex) {
            throw new ImageMaterialException(MaterialReasons.FILE_ENCRYPTED, "read", "文档已加密: " + ex.getMessage(), ex);
        } catch (IOException | InvalidFormatException | RuntimeException ex) {
            throw new ImageMaterialException(MaterialReasons.FILE_INVALID, "read",
                    "文档读取失败（可能损坏或格式不符）: " + ex.getMessage(), ex);
        }
    }

    /**
     * Build the explicit unsupported error for WPS native and unknown formats.
     *
     * @param format detected format
     * @param file   document file
     * @return the structured exception
     */
    private static ImageMaterialException unsupportedFormat(DocumentFormats format, Path file) {
        String hint = format.isWpsNative()
                ? "WPS 原生格式一期不支持：无开源 Java 库；需二期经 LibreOffice 受控转换为标准格式（产物为新版本文件）"
                : "格式不识别；纯文本/CSV 请改用 read_file 工具";
        return new ImageMaterialException(MaterialReasons.FORMAT_UNSUPPORTED, "detect",
                hint + ": " + file.getFileName());
    }

    /**
     * Read docx paragraphs and optionally tables.
     *
     * @param file    document file
     * @param options range options
     * @return content facts
     * @throws IOException when the package cannot be opened
     * @throws InvalidFormatException when the OOXML container cannot be parsed
     * @throws ImageMaterialException with a structured reason on malformed options or unreadable content
     */
    private static Map<String, Object> readDocx(Path file, Map<String, Object> options)
            throws IOException, InvalidFormatException, ImageMaterialException {
        int maxItems = ReadOptions.maxItems(options);
        try (OPCPackage pkg = OPCPackage.open(file.toFile(), PackageAccess.READ);
                XWPFDocument doc = new XWPFDocument(pkg)) {
            List<XWPFParagraph> paragraphs = doc.getParagraphs();
            int[] range = ReadOptions.range(options, "paragraphs", paragraphs.size(), maxItems);
            List<Map<String, Object>> items = new ArrayList<>();
            int imageCount = 0;
            for (int i = range[0]; i < range[1]; i++) {
                XWPFParagraph paragraph = paragraphs.get(i);
                int pictures = countPictures(paragraph);
                imageCount += pictures;
                items.add(paragraphItem(i, paragraph.getText(), paragraph.getStyle(), pictures));
            }
            Map<String, Object> facts = baseFacts(new BaseFactsSpec("docx", "paragraphs", paragraphs.size(), maxItems),
                    items, range);
            facts.put("tableCount", doc.getTables().size());
            facts.put("imageCountInRange", imageCount);
            if (ReadOptions.flag(options, "tables")) {
                facts.put("tables", readTables(doc.getTables(), ReadOptions.maxRows(options)));
            }
            facts.put("pagesAvailable", false);
            facts.put("pagesReason", "无布局引擎，Word 页码不稳定；分页与页面渲染属二期轨道（L2 §4.5.2）");
            facts.put("meta", docxMeta(doc));
            return facts;
        }
    }

    /**
     * Count embedded pictures of one paragraph.
     *
     * @param paragraph paragraph to scan
     * @return embedded picture count
     */
    private static int countPictures(XWPFParagraph paragraph) {
        int count = 0;
        for (XWPFRun run : paragraph.getRuns()) {
            count += run.getEmbeddedPictures().size();
        }
        return count;
    }

    /**
     * Build one paragraph fact item.
     *
     * @param index    zero based paragraph index
     * @param text     paragraph text
     * @param style    paragraph style id, may be null
     * @param pictures embedded picture count
     * @return the fact item
     */
    private static Map<String, Object> paragraphItem(int index, String text, String style, int pictures) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("index", index);
        item.put("text", text);
        if (style != null) {
            item.put("style", style);
        }
        if (pictures > 0) {
            item.put("images", pictures);
        }
        return item;
    }

    /**
     * Read docx tables into cell text grids.
     *
     * @param tables  document tables
     * @param maxRows per table row cap
     * @return table facts
     */
    private static List<Map<String, Object>> readTables(List<XWPFTable> tables, int maxRows) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (int t = 0; t < tables.size(); t++) {
            result.add(tableFact(t, tables.get(t), maxRows));
        }
        return result;
    }

    /**
     * Build the fact block of one docx table within the row budget.
     *
     * @param index   zero based table index
     * @param table   table to read
     * @param maxRows per table row cap
     * @return the table fact with its row grid
     */
    private static Map<String, Object> tableFact(int index, XWPFTable table, int maxRows) {
        List<List<String>> rows = new ArrayList<>();
        for (XWPFTableRow row : table.getRows()) {
            if (rows.size() >= maxRows) {
                break;
            }
            rows.add(cellsOf(row));
        }
        Map<String, Object> fact = new LinkedHashMap<>();
        fact.put("tableIndex", index);
        fact.put("rowCount", table.getNumberOfRows());
        fact.put("returnedRows", rows.size());
        fact.put("rows", rows);
        return fact;
    }

    /**
     * Extract the cell text grid of one docx table row.
     *
     * @param row table row
     * @return cell texts in column order
     */
    private static List<String> cellsOf(XWPFTableRow row) {
        List<String> cells = new ArrayList<>();
        for (XWPFTableCell cell : row.getTableCells()) {
            cells.add(cell.getText());
        }
        return cells;
    }

    /**
     * Extract core properties of a docx document.
     *
     * @param doc document
     * @return metadata facts
     */
    private static Map<String, Object> docxMeta(XWPFDocument doc) {
        Map<String, Object> meta = new LinkedHashMap<>();
        var props = doc.getProperties().getCoreProperties();
        putIfPresent(meta, "title", props.getTitle());
        putIfPresent(meta, "author", props.getCreator());
        if (props.getCreated() != null) {
            meta.put("created", props.getCreated().toInstant().toString());
        }
        if (props.getModified() != null) {
            meta.put("modified", props.getModified().toInstant().toString());
        }
        return meta;
    }

    /**
     * Put a metadata value when it is non-blank.
     *
     * @param meta  metadata map
     * @param key   metadata key
     * @param value metadata value, may be null
     */
    private static void putIfPresent(Map<String, Object> meta, String key, String value) {
        if (value != null && !value.isBlank()) {
            meta.put(key, value);
        }
    }

    /**
     * Read a spreadsheet range shared by xlsx/xlsm and xls.
     *
     * @param file     workbook file
     * @param options  range options
     * @param isOoxml  true for XSSF, false for HSSF
     * @return content facts
     * @throws IOException when the workbook cannot be opened
     * @throws InvalidFormatException when the OOXML container cannot be parsed
     * @throws ImageMaterialException with a structured reason on malformed options or unreadable content
     */
    private static Map<String, Object> readWorkbook(Path file, Map<String, Object> options, boolean isOoxml)
            throws IOException, InvalidFormatException, ImageMaterialException {
        try (Workbook workbook = openWorkbook(file, isOoxml)) {
            List<Map<String, Object>> sheetFacts = new ArrayList<>();
            for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
                Sheet sheet = workbook.getSheetAt(i);
                Map<String, Object> fact = new LinkedHashMap<>();
                fact.put("name", sheet.getSheetName());
                fact.put("firstRow", sheet.getFirstRowNum());
                fact.put("lastRow", sheet.getLastRowNum());
                sheetFacts.add(fact);
            }
            Map<String, Object> facts = new LinkedHashMap<>();
            facts.put("kind", isOoxml ? "xlsx" : "xls");
            facts.put("sheets", sheetFacts);
            Optional<String> sheetName = ReadOptions.text(options, "sheet");
            if (sheetName.isPresent()) {
                facts.put("content", readSheetRange(workbook, sheetName.get(), options));
            }
            facts.put("formulaPolicy", "cached");
            facts.put("pagesAvailable", false);
            facts.put("pagesReason", "工作表无天然页码；打印视图页码属二期渲染轨道");
            return facts;
        }
    }

    /**
     * Open a workbook read-only per container type.
     *
     * @param file    workbook file
     * @param isOoxml true for XSSF
     * @return the opened workbook
     * @throws IOException when opening fails
     * @throws InvalidFormatException when the OOXML container cannot be parsed
     */
    private static Workbook openWorkbook(Path file, boolean isOoxml) throws IOException, InvalidFormatException {
        if (isOoxml) {
            OPCPackage pkg = OPCPackage.open(file.toFile(), PackageAccess.READ);
            return new XSSFWorkbook(pkg);
        }
        return new HSSFWorkbook(new POIFSFileSystem(file.toFile(), true));
    }

    /**
     * Read one sheet range as cell facts.
     *
     * @param workbook  opened workbook
     * @param sheetName target sheet name
     * @param options   range options with optional A1 range or row bounds
     * @return sheet content facts
     * @throws ImageMaterialException with {@code CONTENT_INVALID} when the sheet or range is bad
     */
    private static Map<String, Object> readSheetRange(Workbook workbook, String sheetName, Map<String, Object> options)
            throws ImageMaterialException {
        Sheet sheet = workbook.getSheet(sheetName);
        if (sheet == null) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "read",
                    "工作表不存在: " + sheetName + ", 可用: " + sheetNames(workbook));
        }
        int maxRows = ReadOptions.maxRows(options);
        int[] bounds = sheetBounds(sheet, options);
        List<Map<String, Object>> rows = new ArrayList<>();
        int returned = 0;
        boolean isTruncated = false;
        for (int r = bounds[0]; r <= bounds[1]; r++) {
            Row row = sheet.getRow(r);
            if (row == null) {
                continue;
            }
            if (returned >= maxRows) {
                isTruncated = true;
                break;
            }
            rows.add(rowFact(row, options));
            returned++;
        }
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("sheet", sheetName);
        content.put("rowRange", List.of(bounds[0] + 1, isTruncated ? bounds[0] + returned : bounds[1] + 1));
        content.put("rows", rows);
        if (isTruncated) {
            content.put("truncatedRanges", List.of(
                    Map.of("rows", List.of(bounds[0] + returned + 1, bounds[1] + 1), "reason", "maxRows=" + maxRows)));
        }
        return content;
    }

    /**
     * List all sheet names for error messages.
     *
     * @param workbook opened workbook
     * @return sheet names
     */
    private static List<String> sheetNames(Workbook workbook) {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
            names.add(workbook.getSheetName(i));
        }
        return names;
    }

    /**
     * Resolve the zero-based inclusive row bounds of a sheet read.
     *
     * @param sheet   target sheet
     * @param options options with optional A1 range or rows bounds
     * @return two element array with first and last row index
     * @throws ImageMaterialException with {@code CONTENT_INVALID} on a malformed range
     */
    private static int[] sheetBounds(Sheet sheet, Map<String, Object> options) throws ImageMaterialException {
        Optional<String> a1Range = ReadOptions.text(options, "range");
        if (a1Range.isPresent()) {
            return a1Bounds(a1Range.get(), sheet.getLastRowNum());
        }
        int[] rows = ReadOptions.optionalRange(options, "rows");
        int first = rows.length == 0 ? sheet.getFirstRowNum() : rows[0] - 1;
        int last = rows.length == 0 ? sheet.getLastRowNum() : rows[1] - 1;
        if (first < 0 || last < first) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "read", "rows 范围非法");
        }
        return new int[]{first, Math.min(last, sheet.getLastRowNum())};
    }

    /**
     * Parse an A1 style range into row bounds.
     *
     * @param a1Range  range like {@code A1:C50} or {@code B2}
     * @param lastRow  last row index of the sheet
     * @return two element array with first and last row index
     * @throws ImageMaterialException with {@code CONTENT_INVALID} on a malformed range
     */
    private static int[] a1Bounds(String a1Range, int lastRow) throws ImageMaterialException {
        String[] halves = a1Range.split(":");
        try {
            CellReference first = new CellReference(halves[0].trim());
            int last = halves.length > 1 ? new CellReference(halves[1].trim()).getRow() : first.getRow();
            if (first.getRow() < 0 || last < first.getRow()) {
                throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "read", "range 非法: " + a1Range);
            }
            return new int[]{first.getRow(), Math.min(last, lastRow)};
        } catch (IllegalArgumentException ex) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "read",
                    "range 必须是 A1 或 A1:C50 形态: " + a1Range, ex);
        }
    }

    /**
     * Build cell facts of one row.
     *
     * @param row     sheet row
     * @param options read options
     * @return row fact with cells
     */
    private static Map<String, Object> rowFact(Row row, Map<String, Object> options) {
        List<Map<String, Object>> cells = new ArrayList<>();
        for (Cell cell : row) {
            Map<String, Object> fact = cellFact(cell, ReadOptions.flagDefaultTrue(options, "includeFormulas"));
            if (!fact.isEmpty()) {
                cells.add(fact);
            }
        }
        Map<String, Object> fact = new LinkedHashMap<>();
        fact.put("row", row.getRowNum() + 1);
        fact.put("cells", cells);
        return fact;
    }

    /**
     * Build one cell fact with formula and cached value semantics.
     *
     * @param cell             spreadsheet cell
     * @param includeFormulas  whether formula text is included
     * @return the cell fact, or an empty map for blank cells
     */
    private static Map<String, Object> cellFact(Cell cell, boolean includeFormulas) {
        CellType type = cell.getCellType();
        if (type == CellType.BLANK) {
            return Map.of();
        }
        Map<String, Object> fact = new LinkedHashMap<>();
        fact.put("ref", new CellReference(cell.getRowIndex(), cell.getColumnIndex()).formatAsString());
        if (type == CellType.FORMULA) {
            if (includeFormulas) {
                fact.put("formula", cell.getCellFormula());
            }
            fact.put("valueType", "cached");
            type = cell.getCachedFormulaResultType();
        }
        switch (type) {
            case STRING -> {
                fact.put("type", "string");
                fact.put("value", cell.getStringCellValue());
            }
            case NUMERIC -> {
                if (DateUtil.isCellDateFormatted(cell)) {
                    fact.put("type", "date");
                    fact.put("value", cell.getLocalDateTimeCellValue().toString());
                } else {
                    fact.put("type", "number");
                    fact.put("value", cell.getNumericCellValue());
                }
            }
            case BOOLEAN -> {
                fact.put("type", "boolean");
                fact.put("value", cell.getBooleanCellValue());
            }
            case ERROR -> {
                fact.put("type", "error");
                fact.put("value", "ERROR:" + cell.getErrorCellValue());
            }
            default -> {
                return Map.of();
            }
        }
        return fact;
    }

    /**
     * Read PDF pages with scanned page marking.
     *
     * @param file    PDF file
     * @param options range options
     * @return content facts
     * @throws IOException when the document cannot be loaded
     * @throws ImageMaterialException with a structured reason on malformed options or unreadable content
     */
    private static Map<String, Object> readPdf(Path file, Map<String, Object> options)
            throws IOException, ImageMaterialException {
        try (PDDocument doc = PDDocument.load(file.toFile())) {
            int pageCount = doc.getNumberOfPages();
            int maxPages = Math.min(ReadOptions.maxPages(options), pageCount);
            int[] pages = ReadOptions.pageRange(options, pageCount, maxPages);
            List<Map<String, Object>> items = new ArrayList<>();
            List<Map<String, Object>> unrecognized = new ArrayList<>();
            boolean isTablesRequested = ReadOptions.flag(options, "tables");
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            for (int page = pages[0]; page <= pages[1]; page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String text = stripper.getText(doc);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("page", page);
                item.put("text", text);
                items.add(item);
                if (text.isBlank()) {
                    unrecognized.add(
                            Map.of("pages", List.of(page), "reason", "无文本层（扫描页）；请经 render（二期）转图片后用 CORE-002 观察/OCR"));
                }
            }
            Map<String, Object> facts = new LinkedHashMap<>();
            facts.put("kind", "pdf");
            facts.put("pageCount", pageCount);
            facts.put("readRange", List.of(pages[0], pages[1]));
            facts.put("pages", items);
            facts.put("unrecognizedRanges", unrecognized);
            if (pages[1] < pageCount) {
                facts.put("unreadRanges",
                        List.of(Map.of("pages", List.of(pages[1] + 1, pageCount), "reason", "maxPages=" + maxPages)));
            }
            facts.put("pagesAvailable", true);
            facts.put("meta", pdfMeta(doc));
            if (isTablesRequested) {
                facts.put("unsupportedOptions", List.of(Map.of("option", "tables", "reason",
                        "PDF 表格提取一期不提供（未引入表格识别依赖）；表格数据请改用 xlsx/docx 源，" + "或走二期脚本轨道（render 转图片后交观察/OCR 能力处理）")));
            }
            return facts;
        }
    }

    /**
     * Extract PDF document information.
     *
     * @param doc loaded document
     * @return metadata facts
     */
    private static Map<String, Object> pdfMeta(PDDocument doc) {
        PDDocumentInformation info = doc.getDocumentInformation();
        Map<String, Object> meta = new LinkedHashMap<>();
        putIfPresent(meta, "title", info.getTitle());
        putIfPresent(meta, "author", info.getAuthor());
        putIfPresent(meta, "producer", info.getProducer());
        if (info.getCreationDate() != null) {
            meta.put("created", info.getCreationDate().toInstant().toString());
        }
        return meta;
    }

    /**
     * Read pptx slide text and picture counts.
     *
     * @param file    presentation file
     * @param options range options
     * @return content facts
     * @throws IOException when the package cannot be opened
     * @throws InvalidFormatException when the OOXML container cannot be parsed
     * @throws ImageMaterialException with a structured reason on malformed options or unreadable content
     */
    private static Map<String, Object> readPptx(Path file, Map<String, Object> options)
            throws IOException, InvalidFormatException, ImageMaterialException {
        int maxItems = ReadOptions.maxItems(options);
        try (OPCPackage pkg = OPCPackage.open(file.toFile(), PackageAccess.READ);
                XMLSlideShow show = new XMLSlideShow(pkg)) {
            List<XSLFSlide> slides = show.getSlides();
            int[] range = ReadOptions.range(options, "slides", slides.size(), maxItems);
            List<Map<String, Object>> items = new ArrayList<>();
            for (int i = range[0]; i < range[1]; i++) {
                items.add(slideItem(i + 1, shapesOf(slides.get(i))));
            }
            Map<String, Object> facts = baseFacts(new BaseFactsSpec("pptx", "slides", slides.size(), maxItems), items,
                    range);
            facts.put("pagesAvailable", true);
            facts.put("pagesReason", "幻灯片序号即页序；渲染成图属二期轨道");
            return facts;
        }
    }

    /**
     * Extract text and picture facts of one pptx slide.
     *
     * @param slide slide to scan
     * @return shape fact list
     */
    private static List<Map<String, Object>> shapesOf(XSLFSlide slide) {
        List<Map<String, Object>> shapes = new ArrayList<>();
        for (XSLFShape shape : slide.getShapes()) {
            shapes.add(shapeFact(shape, shapes.size()));
        }
        return shapes;
    }

    /**
     * Build the fact block of one pptx shape.
     *
     * @param shape shape to describe
     * @param index zero based shape index within the slide
     * @return the shape fact
     */
    private static Map<String, Object> shapeFact(XSLFShape shape, int index) {
        Map<String, Object> fact = new LinkedHashMap<>();
        fact.put("shapeIndex", index);
        if (shape instanceof XSLFTextShape textShape) {
            fact.put("text", textShape.getText());
        }
        if (shape instanceof XSLFPictureShape) {
            fact.put("picture", true);
        }
        return fact;
    }

    /**
     * Build one slide fact item.
     *
     * @param slideNumber one based slide number
     * @param shapes      shape facts
     * @return the slide item
     */
    private static Map<String, Object> slideItem(int slideNumber, List<Map<String, Object>> shapes) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("slide", slideNumber);
        item.put("shapes", shapes);
        return item;
    }

    /**
     * Read legacy doc paragraphs.
     *
     * @param file    document file
     * @param options range options
     * @return content facts
     * @throws IOException when the file cannot be opened
     * @throws ImageMaterialException with a structured reason on malformed options or unreadable content
     */
    private static Map<String, Object> readDoc(Path file, Map<String, Object> options)
            throws IOException, ImageMaterialException {
        int maxItems = ReadOptions.maxItems(options);
        try (InputStream in = Files.newInputStream(file);
                HWPFDocument doc = new HWPFDocument(in);
                WordExtractor extractor = new WordExtractor(doc)) {
            String[] texts = extractor.getParagraphText();
            int[] range = ReadOptions.range(options, "paragraphs", texts.length, maxItems);
            List<Map<String, Object>> items = new ArrayList<>();
            for (int i = range[0]; i < range[1]; i++) {
                items.add(paragraphItem(i, texts[i], null, 0));
            }
            Map<String, Object> facts = baseFacts(new BaseFactsSpec("doc", "paragraphs", texts.length, maxItems), items,
                    range);
            facts.put("editNote", ".doc 一期只读（HWPF 写支持不完整）；编辑需求走二期 LibreOffice 转 .docx");
            facts.put("pagesAvailable", false);
            facts.put("pagesReason", "旧格式无布局引擎；页码属二期渲染轨道");
            return facts;
        }
    }

    /**
     * Read legacy ppt slide text.
     *
     * @param file    presentation file
     * @param options range options
     * @return content facts
     * @throws IOException when the file cannot be opened
     * @throws ImageMaterialException with a structured reason on malformed options or unreadable content
     */
    private static Map<String, Object> readPpt(Path file, Map<String, Object> options)
            throws IOException, ImageMaterialException {
        int maxItems = ReadOptions.maxItems(options);
        try (POIFSFileSystem fs = new POIFSFileSystem(file.toFile(), true);
                HSLFSlideShow show = new HSLFSlideShow(fs)) {
            List<HSLFSlide> slides = show.getSlides();
            int[] range = ReadOptions.range(options, "slides", slides.size(), maxItems);
            List<Map<String, Object>> items = new ArrayList<>();
            for (int i = range[0]; i < range[1]; i++) {
                List<Map<String, Object>> shapes = new ArrayList<>();
                int index = 0;
                for (HSLFShape shape : slides.get(i).getShapes()) {
                    Map<String, Object> fact = new LinkedHashMap<>();
                    fact.put("shapeIndex", index++);
                    if (shape instanceof HSLFTextShape textShape) {
                        fact.put("text", textShape.getText());
                    }
                    shapes.add(fact);
                }
                items.add(slideItem(i + 1, shapes));
            }
            Map<String, Object> facts = baseFacts(new BaseFactsSpec("ppt", "slides", slides.size(), maxItems), items,
                    range);
            facts.put("editNote", ".ppt 文本编辑为 HSLF 全文件重写保存，复杂元素可能丢失（L2 §4.5.1 边界）");
            facts.put("pagesAvailable", true);
            facts.put("pagesReason", "幻灯片序号即页序；渲染成图属二期轨道");
            return facts;
        }
    }

    /**
     * Bundled skeleton parameters of one read call.
     *
     * @param kind     format kind label
     * @param unitName item unit name such as paragraphs
     * @param total    total unit count in the document
     * @param maxItems applied item budget
     */
    private record BaseFactsSpec(String kind, String unitName, int total, int maxItems) {
    }

    /**
     * Assemble the shared facts skeleton with truncated range marking.
     *
     * @param spec  bundled skeleton parameters of the read call
     * @param items content items
     * @param range returned range bounds with exclusive end
     * @return the fact map
     */
    private static Map<String, Object> baseFacts(BaseFactsSpec spec, List<Map<String, Object>> items, int[] range) {
        String kind = spec.kind();
        String unitName = spec.unitName();
        int total = spec.total();
        int maxItems = spec.maxItems();
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("kind", kind);
        facts.put(unitName, items);
        facts.put("total" + capitalize(unitName), total);
        facts.put("readRange", List.of(range[0], Math.max(range[0], range[1] - 1)));
        if (range[1] < total) {
            facts.put("truncatedRanges",
                    List.of(Map.of(unitName, List.of(range[1], total - 1), "reason", "maxItems=" + maxItems)));
        }
        return facts;
    }

    /**
     * Capitalize a unit name for fact keys.
     *
     * @param value unit name
     * @return capitalized value
     */
    private static String capitalize(String value) {
        return value.isEmpty() ? value : Character.toUpperCase(value.charAt(0)) + value.substring(1);
    }
}
