/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.multimodal.ToolOutputs;
import com.openjiuwen.agents.multimodal.documents.DocumentFixtures;
import com.openjiuwen.harness.tools.ToolOutput;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.interactive.form.PDTextField;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Contract tests of document_edit_text, sheet_edit and pdf_edit including
 * immutability, version semantics and explicit failure surfaces.
 *
 * @since 0.1.3
 */
class DocumentEditToolsTest {
    /**
     * Cast the tool output data payload to a map.
     *
     * @param output tool output to project
     * @return the data payload as a string keyed map
     */
    private static Map<String, Object> dataOf(ToolOutput output) {
        return ToolOutputs.asMap(output.getData());
    }

    /**
     * Cast one invoke result to ToolOutput.
     *
     * @param result raw tool invocation result
     * @return the tool output
     */
    private static ToolOutput run(Object result) {
        return ToolOutputs.output(result);
    }

    /**
     * Build one replacement instruction map.
     *
     * @param search literal search text
     * @param with   replacement text
     * @return one replacement instruction
     */
    private static Map<String, Object> replacement(String search, String with) {
        return Map.of("search", search, "replace", with);
    }

    @Test
    void editTextDocxPublishesNewVersionAndKeepsOriginal(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.docx(dir);
        byte[] originalBytes = Files.readAllBytes(source);
        Path output = dir.resolve("out").resolve("edited.docx");
        ToolOutput result = run(new DocumentEditTextTool(dir.toString()).invoke(Map.of("path", source.toString(),
                "output_path", output.toString(), "replacements", List.of(replacement("ALPHA-TOKEN", "BETA-TOKEN")))));
        assertThat(result.isSuccess()).isTrue();
        assertThat(dataOf(result).get("matched")).isEqualTo(1);
        assertThat(dataOf(result).get("saveMode")).isEqualTo("zip-xml-fidelity");
        assertThat(Files.exists(output)).isTrue();
        assertThat(Files.readAllBytes(source)).isEqualTo(originalBytes);
        assertThat(dataOf(result).get("version")).isNotEqualTo(dataOf(result).get("parentVersion"));

        ToolOutput readBack = run(new DocumentReadTool(dir.toString()).invoke(Map.of("path", output.toString())));
        assertThat(String.valueOf(readBack.getData())).contains("BETA-TOKEN").doesNotContain("ALPHA-TOKEN");
    }

    @Test
    void editTextDryRunWritesNothing(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.docx(dir);
        Path output = dir.resolve("edited.docx");
        ToolOutput result = run(
                new DocumentEditTextTool(dir.toString()).invoke(Map.of("path", source.toString(), "output_path",
                        output.toString(), "replacements", List.of(replacement("ALPHA-TOKEN", "X")), "dry_run", true)));
        assertThat(result.isSuccess()).isTrue();
        assertThat(dataOf(result).get("matched")).isEqualTo(1);
        assertThat(Files.exists(output)).isFalse();
    }

    @Test
    void editTextZeroMatchPublishesNothing(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.docx(dir);
        Path output = dir.resolve("edited.docx");
        ToolOutput result = run(new DocumentEditTextTool(dir.toString()).invoke(Map.of("path", source.toString(),
                "output_path", output.toString(), "replacements", List.of(replacement("ABSENT-TOKEN", "X")))));
        assertThat(result.isSuccess()).isTrue();
        assertThat(dataOf(result).get("matched")).isEqualTo(0);
        assertThat(Files.exists(output)).isFalse();
        assertThat(dataOf(result).get("note")).asString().contains("document_search");
    }

    @Test
    void editTextVersionConflictFails(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.docx(dir);
        ToolOutput result = run(new DocumentEditTextTool(dir.toString())
                .invoke(Map.of("path", source.toString(), "output_path", dir.resolve("edited.docx").toString(),
                        "replacements", List.of(replacement("ALPHA-TOKEN", "X")), "expected_version", "deadbeef")));
        assertThat(result.isSuccess()).isFalse();
        assertThat(dataOf(result).get("reason")).isEqualTo("VERSION_CONFLICT");
    }

    @Test
    void editTextRefusesSilentOverwrite(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.docx(dir);
        Path output = dir.resolve("edited.docx");
        DocumentEditTextTool tool = new DocumentEditTextTool(dir.toString());
        run(tool.invoke(Map.of("path", source.toString(), "output_path", output.toString(), "replacements",
                List.of(replacement("ALPHA-TOKEN", "X1")))));
        ToolOutput second = run(tool.invoke(Map.of("path", source.toString(), "output_path", output.toString(),
                "replacements", List.of(replacement("Second", "X2")))));
        assertThat(second.isSuccess()).isFalse();
        assertThat(dataOf(second).get("reason")).isEqualTo("CONTENT_INVALID");
        ToolOutput third = run(tool.invoke(Map.of("path", source.toString(), "output_path", output.toString(),
                "replacements", List.of(replacement("Second", "X2")), "overwrite", true)));
        assertThat(third.isSuccess()).isTrue();
    }

    @Test
    void editTextPptxFidelity(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.pptxSplitRuns(dir);
        Path output = dir.resolve("edited.pptx");
        ToolOutput result = run(new DocumentEditTextTool(dir.toString()).invoke(Map.of("path", source.toString(),
                "output_path", output.toString(), "replacements", List.of(replacement("Hello, world", "Greetings")))));
        assertThat(result.isSuccess()).isTrue();
        assertThat(dataOf(result).get("matched")).isEqualTo(1);
        ToolOutput readBack = run(new DocumentReadTool(dir.toString()).invoke(Map.of("path", output.toString())));
        assertThat(String.valueOf(readBack.getData())).contains("Greetings! PPTX-TOKEN");
    }

    @Test
    void editTextLegacyPptFullRewrite(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.ppt(dir);
        Path output = dir.resolve("edited.ppt");
        ToolOutput result = run(new DocumentEditTextTool(dir.toString()).invoke(Map.of("path", source.toString(),
                "output_path", output.toString(), "replacements", List.of(replacement("PPT-TOKEN", "PPT-NEW")))));
        assertThat(result.isSuccess()).isTrue();
        assertThat(dataOf(result).get("matched")).isEqualTo(1);
        assertThat(dataOf(result).get("saveMode")).isEqualTo("hslf-full-rewrite");
        ToolOutput readBack = run(new DocumentReadTool(dir.toString()).invoke(Map.of("path", output.toString())));
        assertThat(String.valueOf(readBack.getData())).contains("PPT-NEW");
    }

    @Test
    void editTextRejectsWrongFormat(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.xlsx(dir);
        ToolOutput result = run(new DocumentEditTextTool(dir.toString()).invoke(Map.of("path", source.toString(),
                "output_path", dir.resolve("edited.docx").toString(), "replacements", List.of(replacement("a", "b")))));
        assertThat(result.isSuccess()).isFalse();
        assertThat(dataOf(result).get("reason")).isEqualTo("FORMAT_UNSUPPORTED");
    }

    @Test
    void sheetEditSetsCellsAndKeepsOriginal(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.xlsx(dir);
        byte[] originalBytes = Files.readAllBytes(source);
        Path output = dir.resolve("edited.xlsx");
        ToolOutput result = run(new SheetEditTool(dir.toString()).invoke(Map.of("path", source.toString(),
                "output_path", output.toString(), "ops", List.of(Map.of("op", "set_cells", "sheet", "Data", "cells",
                        List.of(Map.of("ref", "B2", "value", 10), Map.of("ref", "C1", "value", "note")))))));
        assertThat(result.isSuccess()).isTrue();
        assertThat(dataOf(result).get("saveMode")).isEqualTo("poi-rewrite");
        assertThat(Files.readAllBytes(source)).isEqualTo(originalBytes);
        ToolOutput readBack = run(new DocumentReadTool(dir.toString())
                .invoke(Map.of("path", output.toString(), "sheet", "Data", "range", "A1:C2")));
        String dump = String.valueOf(readBack.getData());
        assertThat(dump).contains("10.0").contains("note");
    }

    @Test
    void sheetEditInsertRowsShiftsData(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.xlsx(dir);
        Path output = dir.resolve("shifted.xlsx");
        ToolOutput result = run(new SheetEditTool(dir.toString())
                .invoke(Map.of("path", source.toString(), "output_path", output.toString(), "ops",
                        List.of(Map.of("op", "insert_rows", "sheet", "Data", "atRow", 2, "count", 1)))));
        assertThat(result.isSuccess()).isTrue();
        ToolOutput readBack = run(new DocumentReadTool(dir.toString())
                .invoke(Map.of("path", output.toString(), "sheet", "Data", "rows", List.of(1, 5))));
        List<Map<String, Object>> rows = ToolOutputs
                .asMapList((ToolOutputs.asMap(dataOf(readBack).get("content"))).get("rows"));
        assertThat(rows).extracting(row -> row.get("row")).contains(1, 3);
        Map<String, Object> widgetRow = rows.stream().filter(row -> String.valueOf(row).contains("widget")).findFirst()
                .orElseThrow();
        assertThat(widgetRow.get("row")).isEqualTo(3);
    }

    @Test
    void sheetEditRejectsWrongFormat(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.docx(dir);
        ToolOutput result = run(new SheetEditTool(dir.toString()).invoke(Map.of("path", source.toString(),
                "output_path", dir.resolve("edited.xlsx").toString(), "ops", List.of(Map.of("op", "set_cells", "sheet",
                        "x", "cells", List.of(Map.of("ref", "A1", "value", "v")))))));
        assertThat(result.isSuccess()).isFalse();
        assertThat(dataOf(result).get("reason")).isEqualTo("FORMAT_UNSUPPORTED");
    }

    @Test
    void pdfWatermarkAndPageNumberAppendVisibleText(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.pdf(dir);
        Path output = dir.resolve("marked.pdf");
        ToolOutput result = run(new PdfEditTool(dir.toString()).invoke(Map.of("path", source.toString(), "output_path",
                output.toString(), "ops", List.of(Map.of("op", "watermark", "text", "CONFIDENTIAL"),
                        Map.of("op", "page_number", "format", "{n}/{N}")))));
        assertThat(result.isSuccess()).isTrue();
        try (PDDocument doc = PDDocument.load(output.toFile())) {
            assertThat(doc.getNumberOfPages()).isEqualTo(2);
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setStartPage(1);
            stripper.setEndPage(1);
            String text = stripper.getText(doc);
            assertThat(text).contains("CONFID").contains("1/2");
        }
    }

    @Test
    void pdfNonAsciiWatermarkRequiresFont(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.pdf(dir);
        ToolOutput result = run(new PdfEditTool(dir.toString()).invoke(Map.of("path", source.toString(), "output_path",
                dir.resolve("marked.pdf").toString(), "ops", List.of(Map.of("op", "watermark", "text", "机密")))));
        assertThat(result.isSuccess()).isFalse();
        assertThat(dataOf(result).get("reason")).isEqualTo("CONTENT_INVALID");
        assertThat(dataOf(result).get("message")).asString().contains("fontPath");
    }

    @Test
    void pdfExtractAndMerge(@TempDir Path dir) throws Exception {
        Path first = DocumentFixtures.pdf(dir);
        Path secondDir = dir.resolve("second");
        Files.createDirectories(secondDir);

        Path extracted = dir.resolve("extracted.pdf");
        ToolOutput extract = run(new PdfEditTool(dir.toString()).invoke(Map.of("path", first.toString(), "output_path",
                extracted.toString(), "ops", List.of(Map.of("op", "extract", "pages", List.of(2, 2))))));
        assertThat(extract.isSuccess()).isTrue();
        try (PDDocument doc = PDDocument.load(extracted.toFile())) {
            assertThat(doc.getNumberOfPages()).isEqualTo(1);
        }

        Path second = DocumentFixtures.pdf(secondDir);
        Path merged = dir.resolve("merged.pdf");
        ToolOutput merge = run(new PdfEditTool(dir.toString()).invoke(Map.of("path", first.toString(), "output_path",
                merged.toString(), "ops", List.of(Map.of("op", "merge", "inputs", List.of(second.toString()))))));
        assertThat(merge.isSuccess()).isTrue();
        try (PDDocument doc = PDDocument.load(merged.toFile())) {
            assertThat(doc.getNumberOfPages()).isEqualTo(4);
        }
    }

    @Test
    void pdfFillFormSetsFieldValue(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.formPdf(dir);
        Path output = dir.resolve("filled.pdf");
        ToolOutput result = run(new PdfEditTool(dir.toString())
                .invoke(Map.of("path", source.toString(), "output_path", output.toString(), "ops",
                        List.of(Map.of("op", "fill_form", "values", Map.of("name", "FILLED-VALUE"))))));
        assertThat(result.isSuccess()).isTrue();
        try (PDDocument doc = PDDocument.load(output.toFile())) {
            PDTextField field = ToolOutputs.as(doc.getDocumentCatalog().getAcroForm().getField("name"),
                    PDTextField.class);
            assertThat(field.getValue()).isEqualTo("FILLED-VALUE");
        }
    }

    @Test
    void pdfFillFormMissingFieldListsAvailable(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.formPdf(dir);
        ToolOutput result = run(new PdfEditTool(dir.toString())
                .invoke(Map.of("path", source.toString(), "output_path", dir.resolve("filled.pdf").toString(), "ops",
                        List.of(Map.of("op", "fill_form", "values", Map.of("nope", "x"))))));
        assertThat(result.isSuccess()).isFalse();
        assertThat(dataOf(result).get("reason")).isEqualTo("CONTENT_INVALID");
        assertThat(dataOf(result).get("message")).asString().contains("name");
    }

    @Test
    void pdfEditEncryptedFailsExplicitly(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.encryptedPdf(dir);
        ToolOutput result = run(new PdfEditTool(dir.toString()).invoke(Map.of("path", source.toString(), "output_path",
                dir.resolve("out.pdf").toString(), "ops", List.of(Map.of("op", "page_number")))));
        assertThat(result.isSuccess()).isFalse();
        assertThat(dataOf(result).get("reason")).isEqualTo("FILE_ENCRYPTED");
    }

    @Test
    void pdfEditRejectsWrongFormat(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.docx(dir);
        ToolOutput result = run(new PdfEditTool(dir.toString()).invoke(Map.of("path", source.toString(), "output_path",
                dir.resolve("out.pdf").toString(), "ops", List.of(Map.of("op", "page_number")))));
        assertThat(result.isSuccess()).isFalse();
        assertThat(dataOf(result).get("reason")).isEqualTo("FORMAT_UNSUPPORTED");
    }
}
