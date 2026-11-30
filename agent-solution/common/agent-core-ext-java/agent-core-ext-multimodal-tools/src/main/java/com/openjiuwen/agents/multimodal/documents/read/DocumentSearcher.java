/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents.read;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;
import com.openjiuwen.agents.multimodal.documents.DocumentFormats;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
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
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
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
import java.util.Locale;
import java.util.Map;

/**
 * Full-scope literal search with located hits and honest completeness facts.
 *
 * <p>The whole document is always scanned; {@code maxResults} only caps returned
 * hits and never changes the reported total, matching the contract that return
 * limits do not alter search scope facts.</p>
 *
 * @since 0.1.3
 */
public final class DocumentSearcher {
    private static final int SNIPPET_RADIUS = 40;
    private static final int MAX_SCAN_ITEMS = 100_000;

    /**
     * Static search facade; instantiation is not meaningful.
     */
    private DocumentSearcher() {
    }

    /**
     * Search one document.
     *
     * @param file            existing document file
     * @param detection       format detection outcome
     * @param query           literal query text
     * @param maxResults      returned hit cap
     * @param caseSensitive   matching mode
     * @return search facts with hits, total and completeness
     * @throws ImageMaterialException with a structured reason on any failure
     */
    public static Map<String, Object> search(Path file, DocumentFormats.Detection detection, String query,
            int maxResults, boolean caseSensitive) throws ImageMaterialException {
        if (query == null || query.isEmpty()) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "search", "query 不能为空");
        }
        if (detection.isEncrypted()) {
            throw new ImageMaterialException(MaterialReasons.FILE_ENCRYPTED, "search", "文档已加密，一期不做解密");
        }
        DocumentFormats format = detection.format();
        if (!format.isReadSupported()) {
            throw new ImageMaterialException(MaterialReasons.FORMAT_UNSUPPORTED, "search", "该格式一期不支持搜索: " + format);
        }
        HitCollector collector = new HitCollector(maxResults);
        try {
            dispatch(file, format, query, caseSensitive, collector);
        } catch (IOException | InvalidFormatException | RuntimeException ex) {
            throw new ImageMaterialException(MaterialReasons.FILE_INVALID, "search", "搜索失败（可能损坏）: " + ex.getMessage(),
                    ex);
        }
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("query", query);
        facts.put("totalHits", collector.total);
        facts.put("returned", collector.hits.size());
        facts.put("complete", collector.hits.size() >= collector.total);
        facts.put("hits", collector.hits);
        if (collector.isScannedOut) {
            facts.put("scanNote", "扫描条目达到上限 " + MAX_SCAN_ITEMS + "，totalHits 为已扫描范围内的真实计数");
        }
        return facts;
    }

    /**
     * Route the search to the format specific scanner.
     *
     * @param file          document file
     * @param format        detected format
     * @param query         literal query
     * @param caseSensitive matching mode
     * @param collector     hit collector
     * @throws IOException when the file cannot be parsed
     * @throws InvalidFormatException when the OOXML container cannot be parsed
     */
    private static void dispatch(Path file, DocumentFormats format, String query, boolean caseSensitive,
            HitCollector collector) throws IOException, InvalidFormatException {
        switch (format) {
            case DOCX -> searchDocx(file, query, caseSensitive, collector);
            case XLSX, XLSM -> searchWorkbook(file, query, caseSensitive, collector, true);
            case XLS -> searchWorkbook(file, query, caseSensitive, collector, false);
            case DOC -> searchDoc(file, query, caseSensitive, collector);
            case PPTX -> searchPptx(file, query, caseSensitive, collector);
            case PPT -> searchPpt(file, query, caseSensitive, collector);
            case PDF -> searchPdf(file, query, caseSensitive, collector);
            default -> throw new IllegalStateException("不支持搜索的格式: " + format);
        }
    }

    /**
     * Scan docx paragraphs and table cells.
     *
     * @param file          document file
     * @param query         literal query
     * @param caseSensitive matching mode
     * @param collector     hit collector
     * @throws IOException when the package cannot be opened
     * @throws InvalidFormatException when the OOXML container cannot be parsed
     */
    private static void searchDocx(Path file, String query, boolean caseSensitive, HitCollector collector)
            throws IOException, InvalidFormatException {
        try (OPCPackage pkg = OPCPackage.open(file.toFile(), PackageAccess.READ);
                XWPFDocument doc = new XWPFDocument(pkg)) {
            List<XWPFParagraph> paragraphs = doc.getParagraphs();
            for (int i = 0; i < paragraphs.size() && collector.continueScan(); i++) {
                collector.offer(paragraphs.get(i).getText(), Map.of("unit", "paragraph", "index", i), query,
                        caseSensitive);
            }
            List<XWPFTable> tables = doc.getTables();
            for (int t = 0; t < tables.size() && collector.continueScan(); t++) {
                searchDocxTable(tables.get(t), t, query, caseSensitive, collector);
            }
        }
    }

    /**
     * Scan one docx table.
     *
     * @param table         table to scan
     * @param tableIndex    zero based table index
     * @param query         literal query
     * @param caseSensitive matching mode
     * @param collector     hit collector
     */
    private static void searchDocxTable(XWPFTable table, int tableIndex, String query, boolean caseSensitive,
            HitCollector collector) {
        int rowIndex = 0;
        for (XWPFTableRow row : table.getRows()) {
            int colIndex = 0;
            for (XWPFTableCell cell : row.getTableCells()) {
                if (!collector.continueScan()) {
                    return;
                }
                collector.offer(cell.getText(),
                        Map.of("unit", "tableCell", "table", tableIndex, "row", rowIndex, "col", colIndex), query,
                        caseSensitive);
                colIndex++;
            }
            rowIndex++;
        }
    }

    /**
     * Scan workbook string cells and formula texts.
     *
     * @param file          workbook file
     * @param query         literal query
     * @param caseSensitive matching mode
     * @param collector     hit collector
     * @param isOoxml       true for XSSF
     * @throws IOException when the workbook cannot be opened
     * @throws InvalidFormatException when the OOXML container cannot be parsed
     */
    private static void searchWorkbook(Path file, String query, boolean caseSensitive, HitCollector collector,
            boolean isOoxml) throws IOException, InvalidFormatException {
        try (Workbook workbook = openWorkbook(file, isOoxml)) {
            for (int s = 0; s < workbook.getNumberOfSheets() && collector.continueScan(); s++) {
                searchSheet(workbook.getSheetAt(s), query, caseSensitive, collector);
            }
        }
    }

    /**
     * Scan one worksheet row by row while the budget allows.
     *
     * @param sheet         worksheet to scan
     * @param query         literal query
     * @param caseSensitive matching mode
     * @param collector     hit collector
     */
    private static void searchSheet(Sheet sheet, String query, boolean caseSensitive, HitCollector collector) {
        for (Row row : sheet) {
            if (!collector.continueScan()) {
                return;
            }
            searchRow(row, sheet.getSheetName(), query, caseSensitive, collector);
        }
    }

    /**
     * Scan the non-empty cells of one row.
     *
     * @param row           row to scan
     * @param sheetName     owning worksheet name for hit locations
     * @param query         literal query
     * @param caseSensitive matching mode
     * @param collector     hit collector
     */
    private static void searchRow(Row row, String sheetName, String query, boolean caseSensitive,
            HitCollector collector) {
        for (Cell cell : row) {
            String text = cellSearchText(cell);
            if (!text.isEmpty()) {
                collector.offer(text,
                        Map.of("unit", "cell", "sheet", sheetName, "ref",
                                new CellReference(cell.getRowIndex(), cell.getColumnIndex()).formatAsString()),
                        query, caseSensitive);
            }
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
            return new XSSFWorkbook(OPCPackage.open(file.toFile(), PackageAccess.READ));
        }
        return new HSSFWorkbook(new POIFSFileSystem(file.toFile(), true));
    }

    /**
     * Extract the searchable text of one cell.
     *
     * @param cell spreadsheet cell
     * @return text to search, or an empty string when the cell carries none
     */
    private static String cellSearchText(Cell cell) {
        CellType type = cell.getCellType();
        if (type == CellType.FORMULA) {
            return cell.getCellFormula();
        }
        if (type == CellType.STRING) {
            return cell.getStringCellValue();
        }
        return "";
    }

    /**
     * Scan legacy doc paragraphs.
     *
     * @param file          document file
     * @param query         literal query
     * @param caseSensitive matching mode
     * @param collector     hit collector
     * @throws IOException when the file cannot be opened
     */
    private static void searchDoc(Path file, String query, boolean caseSensitive, HitCollector collector)
            throws IOException {
        try (InputStream in = Files.newInputStream(file);
                HWPFDocument doc = new HWPFDocument(in);
                WordExtractor extractor = new WordExtractor(doc)) {
            String[] texts = extractor.getParagraphText();
            for (int i = 0; i < texts.length && collector.continueScan(); i++) {
                collector.offer(texts[i], Map.of("unit", "paragraph", "index", i), query, caseSensitive);
            }
        }
    }

    /**
     * Scan pptx shape texts.
     *
     * @param file          presentation file
     * @param query         literal query
     * @param caseSensitive matching mode
     * @param collector     hit collector
     * @throws IOException when the package cannot be opened
     * @throws InvalidFormatException when the OOXML container cannot be parsed
     */
    private static void searchPptx(Path file, String query, boolean caseSensitive, HitCollector collector)
            throws IOException, InvalidFormatException {
        try (OPCPackage pkg = OPCPackage.open(file.toFile(), PackageAccess.READ);
                XMLSlideShow show = new XMLSlideShow(pkg)) {
            List<XSLFSlide> slides = show.getSlides();
            for (int i = 0; i < slides.size() && collector.continueScan(); i++) {
                int shapeIndex = 0;
                for (XSLFShape shape : slides.get(i).getShapes()) {
                    if (shape instanceof XSLFTextShape textShape) {
                        collector.offer(textShape.getText(),
                                Map.of("unit", "shape", "slide", i + 1, "shapeIndex", shapeIndex), query,
                                caseSensitive);
                    }
                    shapeIndex++;
                }
            }
        }
    }

    /**
     * Scan legacy ppt shape texts.
     *
     * @param file          presentation file
     * @param query         literal query
     * @param caseSensitive matching mode
     * @param collector     hit collector
     * @throws IOException when the file cannot be opened
     */
    private static void searchPpt(Path file, String query, boolean caseSensitive, HitCollector collector)
            throws IOException {
        try (POIFSFileSystem fs = new POIFSFileSystem(file.toFile(), true);
                HSLFSlideShow show = new HSLFSlideShow(fs)) {
            List<HSLFSlide> slides = show.getSlides();
            for (int i = 0; i < slides.size() && collector.continueScan(); i++) {
                int shapeIndex = 0;
                for (HSLFShape shape : slides.get(i).getShapes()) {
                    if (shape instanceof HSLFTextShape textShape) {
                        collector.offer(textShape.getText(),
                                Map.of("unit", "shape", "slide", i + 1, "shapeIndex", shapeIndex), query,
                                caseSensitive);
                    }
                    shapeIndex++;
                }
            }
        }
    }

    /**
     * Scan PDF pages line by line.
     *
     * @param file          PDF file
     * @param query         literal query
     * @param caseSensitive matching mode
     * @param collector     hit collector
     * @throws IOException when the document cannot be loaded
     */
    private static void searchPdf(Path file, String query, boolean caseSensitive, HitCollector collector)
            throws IOException {
        try (PDDocument doc = PDDocument.load(file.toFile())) {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            for (int page = 1; page <= doc.getNumberOfPages() && collector.continueScan(); page++) {
                stripper.setStartPage(page);
                stripper.setEndPage(page);
                String[] lines = stripper.getText(doc).split("\n");
                for (int line = 0; line < lines.length && collector.continueScan(); line++) {
                    collector.offer(lines[line], Map.of("unit", "line", "page", page, "line", line + 1), query,
                            caseSensitive);
                }
            }
        }
    }

    /**
     * Collector counting all matches while capping stored hits.
     */
    private static final class HitCollector {
        private final List<Map<String, Object>> hits = new ArrayList<>();
        private final int maxResults;
        private int total;
        private int scanned;
        private boolean isScannedOut;

        private HitCollector(int maxResults) {
            this.maxResults = maxResults;
        }

        private boolean continueScan() {
            if (scanned >= MAX_SCAN_ITEMS) {
                isScannedOut = true;
                return false;
            }
            return true;
        }

        private void offer(String text, Map<String, Object> location, String query, boolean caseSensitive) {
            scanned++;
            if (text == null || text.isEmpty()) {
                return;
            }
            int occurrences = countOccurrences(text, query, caseSensitive);
            if (occurrences == 0) {
                return;
            }
            total += occurrences;
            if (hits.size() < maxResults) {
                Map<String, Object> hit = new LinkedHashMap<>();
                hit.put("location", location);
                hit.put("occurrences", occurrences);
                hit.put("snippet", snippet(text, query, caseSensitive));
                hits.add(hit);
            }
        }
    }

    /**
     * Count non-overlapping literal occurrences.
     *
     * @param text          haystack
     * @param query         needle
     * @param caseSensitive matching mode
     * @return occurrence count
     */
    private static int countOccurrences(String text, String query, boolean caseSensitive) {
        String haystack = caseSensitive ? text : text.toLowerCase(Locale.ROOT);
        String needle = caseSensitive ? query : query.toLowerCase(Locale.ROOT);
        int count = 0;
        int from = 0;
        while (true) {
            int idx = haystack.indexOf(needle, from);
            if (idx < 0) {
                return count;
            }
            count++;
            from = idx + needle.length();
        }
    }

    /**
     * Build a short snippet around the first match.
     *
     * @param text          haystack
     * @param query         needle
     * @param caseSensitive matching mode
     * @return snippet with ellipsis markers
     */
    private static String snippet(String text, String query, boolean caseSensitive) {
        String haystack = caseSensitive ? text : text.toLowerCase(Locale.ROOT);
        String needle = caseSensitive ? query : query.toLowerCase(Locale.ROOT);
        int idx = haystack.indexOf(needle);
        if (idx < 0) {
            idx = 0;
        }
        int start = Math.max(0, idx - SNIPPET_RADIUS);
        int end = Math.min(text.length(), idx + needle.length() + SNIPPET_RADIUS);
        return (start > 0 ? "…" : "") + text.substring(start, end).trim() + (end < text.length() ? "…" : "");
    }
}
