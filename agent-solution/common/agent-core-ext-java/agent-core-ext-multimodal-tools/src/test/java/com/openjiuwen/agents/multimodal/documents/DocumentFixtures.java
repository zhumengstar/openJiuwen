/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.encryption.AccessPermission;
import org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget;
import org.apache.pdfbox.pdmodel.interactive.form.PDAcroForm;
import org.apache.pdfbox.pdmodel.interactive.form.PDTextField;
import org.apache.poi.hslf.usermodel.HSLFSlide;
import org.apache.poi.hslf.usermodel.HSLFSlideShow;
import org.apache.poi.hslf.usermodel.HSLFTextBox;
import org.apache.poi.hssf.usermodel.HSSFWorkbook;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.wp.usermodel.HeaderFooterType;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextBox;
import org.apache.poi.xslf.usermodel.XSLFTextParagraph;
import org.apache.poi.xslf.usermodel.XSLFTextRun;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFHeader;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFRun;
import org.apache.poi.xwpf.usermodel.XWPFTable;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Deterministic office fixtures built with POI and PDFBox for tool tests.
 *
 * @since 0.1.3
 */
public final class DocumentFixtures {
    /**
     * Static office fixture factory; instantiation is not meaningful.
     */
    private DocumentFixtures() {
    }

    /**
     * Build a docx with two paragraphs, one table and a default header.
     *
     * @param dir target directory
     * @return the fixture path
     * @throws IOException when writing fails
     */
    public static Path docx(Path dir) throws IOException {
        try (XWPFDocument doc = new XWPFDocument()) {
            doc.createParagraph().createRun().setText("First paragraph ALPHA-TOKEN");
            doc.createParagraph().createRun().setText("Second paragraph");
            XWPFTable table = doc.createTable(2, 2);
            table.getRow(0).getCell(0).setText("name");
            table.getRow(0).getCell(1).setText("qty");
            table.getRow(1).getCell(0).setText("widget");
            table.getRow(1).getCell(1).setText("3");
            XWPFHeader header = doc.createHeader(HeaderFooterType.DEFAULT);
            XWPFParagraph headerParagraph = header.getParagraphArray(0) == null
                    ? header.createParagraph()
                    : header.getParagraphArray(0);
            headerParagraph.createRun().setText("HEADER-TOKEN");
            return write(doc, dir, "sample.docx");
        }
    }

    /**
     * Build a docx whose paragraph text is split across two runs.
     *
     * @param dir target directory
     * @return the fixture path
     * @throws IOException when writing fails
     */
    public static Path docxSplitRuns(Path dir) throws IOException {
        try (XWPFDocument doc = new XWPFDocument()) {
            XWPFParagraph paragraph = doc.createParagraph();
            XWPFRun first = paragraph.createRun();
            first.setText("Hello, wo");
            XWPFRun second = paragraph.createRun();
            second.setText("rld! Hello, world!");
            return write(doc, dir, "split.docx");
        }
    }

    /**
     * Build an xlsx with a data sheet, cached formula and a meta sheet.
     *
     * @param dir target directory
     * @return the fixture path
     * @throws IOException when writing fails
     */
    public static Path xlsx(Path dir) throws IOException {
        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            Sheet sheet = workbook.createSheet("Data");
            Row header = sheet.createRow(0);
            header.createCell(0).setCellValue("name");
            header.createCell(1).setCellValue("qty");
            Row data = sheet.createRow(1);
            data.createCell(0).setCellValue("widget");
            data.createCell(1).setCellValue(3.0);
            Row total = sheet.createRow(2);
            total.createCell(0).setCellValue("total");
            total.createCell(1).setCellFormula("SUM(B2:B2)");
            workbook.getCreationHelper().createFormulaEvaluator().evaluateAll();
            workbook.createSheet("Meta").createRow(0).createCell(0).setCellValue("META-TOKEN");
            return write(workbook, dir, "sample.xlsx");
        }
    }

    /**
     * Build a minimal legacy xls workbook.
     *
     * @param dir target directory
     * @return the fixture path
     * @throws IOException when writing fails
     */
    public static Path xls(Path dir) throws IOException {
        try (HSSFWorkbook workbook = new HSSFWorkbook()) {
            Sheet sheet = workbook.createSheet("Legacy");
            sheet.createRow(0).createCell(0).setCellValue("XLS-TOKEN");
            return write(workbook, dir, "sample.xls");
        }
    }

    /**
     * Build a pptx whose slide text is split across two runs.
     *
     * @param dir target directory
     * @return the fixture path
     * @throws IOException when writing fails
     */
    public static Path pptxSplitRuns(Path dir) throws IOException {
        try (XMLSlideShow show = new XMLSlideShow()) {
            XSLFSlide slide = show.createSlide();
            XSLFTextBox box = slide.createTextBox();
            box.clearText();
            XSLFTextParagraph paragraph = box.addNewTextParagraph();
            XSLFTextRun first = paragraph.addNewTextRun();
            first.setText("Hello, wo");
            XSLFTextRun second = paragraph.addNewTextRun();
            second.setText("rld! PPTX-TOKEN");
            return write(show, dir, "sample.pptx");
        }
    }

    /**
     * Build a legacy ppt with one text box.
     *
     * @param dir target directory
     * @return the fixture path
     * @throws IOException when writing fails
     */
    public static Path ppt(Path dir) throws IOException {
        try (HSLFSlideShow show = new HSLFSlideShow()) {
            HSLFSlide slide = show.createSlide();
            HSLFTextBox box = slide.createTextBox();
            box.setText("PPT-TOKEN hello");
            return write(show, dir, "sample.ppt");
        }
    }

    /**
     * Build a PDF with one text page and one text-less page.
     *
     * @param dir target directory
     * @return the fixture path
     * @throws IOException when writing fails
     */
    public static Path pdf(Path dir) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            PDPage textPage = new PDPage(PDRectangle.A4);
            doc.addPage(textPage);
            try (PDPageContentStream cs = new PDPageContentStream(doc, textPage)) {
                cs.beginText();
                cs.setFont(PDType1Font.HELVETICA, 12);
                cs.newLineAtOffset(50, 700);
                cs.showText("PDF-TOKEN page one");
                cs.endText();
            }
            doc.addPage(new PDPage(PDRectangle.A4));
            Path target = dir.resolve("sample.pdf");
            doc.save(target.toFile());
            return target;
        }
    }

    /**
     * Build a PDF protected with a user password.
     *
     * @param dir target directory
     * @return the fixture path
     * @throws IOException when writing fails
     */
    public static Path encryptedPdf(Path dir) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            doc.addPage(new PDPage(PDRectangle.A4));
            AccessPermission permission = new AccessPermission();
            StandardProtectionPolicy policy = new StandardProtectionPolicy("owner-secret", "user-secret", permission);
            policy.setEncryptionKeyLength(128);
            doc.protect(policy);
            Path target = dir.resolve("locked.pdf");
            doc.save(target.toFile());
            return target;
        }
    }

    /**
     * Build a PDF carrying one AcroForm text field named {@code name}.
     *
     * @param dir target directory
     * @return the fixture path
     * @throws IOException when writing fails
     */
    public static Path formPdf(Path dir) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            PDAcroForm form = new PDAcroForm(doc);
            doc.getDocumentCatalog().setAcroForm(form);
            PDTextField field = new PDTextField(form);
            field.setPartialName("name");
            field.setDefaultAppearance("/Helv 12 Tf 0 g");
            form.getFields().add(field);
            PDAnnotationWidget widget = field.getWidgets().get(0);
            widget.setRectangle(new PDRectangle(50, 700, 200, 20));
            widget.setPage(page);
            page.getAnnotations().add(widget);
            Path target = dir.resolve("form.pdf");
            doc.save(target.toFile());
            return target;
        }
    }

    /**
     * Build a fake WPS native file (extension only, content irrelevant).
     *
     * @param dir target directory
     * @return the fixture path
     * @throws IOException when writing fails
     */
    public static Path wpsDummy(Path dir) throws IOException {
        Path target = dir.resolve("legacy.wps");
        Files.write(target, "not-a-real-wps".getBytes(StandardCharsets.UTF_8));
        return target;
    }

    /**
     * Unzip a container into a part name to bytes map for fidelity comparison.
     *
     * @param file zip container
     * @return part bytes by entry name
     * @throws IOException when reading fails
     */
    public static Map<String, byte[]> unzip(Path file) throws IOException {
        Map<String, byte[]> parts = new LinkedHashMap<>();
        try (ZipFile zip = new ZipFile(file.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (!entry.isDirectory()) {
                    parts.put(entry.getName(), zip.getInputStream(entry).readAllBytes());
                }
            }
        }
        return parts;
    }

    /**
     * Write a POI document to the target directory.
     *
     * @param document POI document
     * @param dir      target directory
     * @param name     file name
     * @return the written path
     * @throws IOException when writing fails
     */
    private static Path write(org.apache.poi.ooxml.POIXMLDocument document, Path dir, String name) throws IOException {
        Path target = dir.resolve(name);
        try (OutputStream out = Files.newOutputStream(target)) {
            document.write(out);
        }
        return target;
    }

    /**
     * Write a legacy HSLF slideshow to the target directory.
     *
     * @param show slideshow document
     * @param dir  target directory
     * @param name file name
     * @return the written path
     * @throws IOException when writing fails
     */
    private static Path write(HSLFSlideShow show, Path dir, String name) throws IOException {
        Path target = dir.resolve(name);
        try (OutputStream out = Files.newOutputStream(target)) {
            show.write(out);
        }
        return target;
    }

    /**
     * Write a legacy HSSF workbook to the target directory.
     *
     * @param workbook workbook document
     * @param dir      target directory
     * @param name     file name
     * @return the written path
     * @throws IOException when writing fails
     */
    private static Path write(HSSFWorkbook workbook, Path dir, String name) throws IOException {
        Path target = dir.resolve(name);
        try (OutputStream out = Files.newOutputStream(target)) {
            workbook.write(out);
        }
        return target;
    }
}
