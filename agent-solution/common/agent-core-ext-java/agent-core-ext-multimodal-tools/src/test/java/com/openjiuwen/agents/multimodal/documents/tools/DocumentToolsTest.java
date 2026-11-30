/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.multimodal.ToolOutputs;
import com.openjiuwen.agents.multimodal.documents.DocumentFixtures;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Contract tests of document_inspect, document_read and document_search.
 *
 * @since 0.1.3
 */
class DocumentToolsTest {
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

    @Test
    void inspectDocxReportsStructureAndOperations(@TempDir Path dir) throws Exception {
        Path file = DocumentFixtures.docx(dir);
        ToolOutput output = run(new DocumentInspectTool(dir.toString()).invoke(Map.of("path", file.toString())));
        assertThat(output.isSuccess()).isTrue();
        assertThat(dataOf(output).get("format")).isEqualTo("DOCX");
        assertThat(dataOf(output).get("version")).asString().hasSize(64);
        Map<String, Object> structure = ToolOutputs.asMap(dataOf(output).get("structure"));
        assertThat(structure.get("paragraphCount")).isEqualTo(2);
        assertThat(structure.get("tableCount")).isEqualTo(1);
        assertThat(structure.get("pagesAvailable")).isEqualTo(false);
        List<String> supported = ToolOutputs.asStringList(dataOf(output).get("supportedOperations"));
        assertThat(supported).contains("read", "search", "edit_text(fidelity)");
        List<Map<String, Object>> unsupported = ToolOutputs.asMapList(dataOf(output).get("unsupportedOperations"));
        assertThat(unsupported).anySatisfy(item -> assertThat(item.get("operation")).isEqualTo("render"));
    }

    @Test
    void inspectXlsxListsSheets(@TempDir Path dir) throws Exception {
        Path file = DocumentFixtures.xlsx(dir);
        ToolOutput output = run(new DocumentInspectTool(dir.toString()).invoke(Map.of("path", file.toString())));
        assertThat(output.isSuccess()).isTrue();
        Map<String, Object> structure = ToolOutputs.asMap(dataOf(output).get("structure"));
        List<Map<String, Object>> sheets = ToolOutputs.asMapList(structure.get("sheets"));
        assertThat(sheets).extracting(sheet -> sheet.get("name")).containsExactly("Data", "Meta");
    }

    @Test
    void inspectPdfReportsTruePageCount(@TempDir Path dir) throws Exception {
        Path file = DocumentFixtures.pdf(dir);
        ToolOutput output = run(new DocumentInspectTool(dir.toString()).invoke(Map.of("path", file.toString())));
        assertThat(output.isSuccess()).isTrue();
        Map<String, Object> structure = ToolOutputs.asMap(dataOf(output).get("structure"));
        assertThat(structure.get("pageCount")).isEqualTo(2);
        assertThat(structure.get("pagesAvailable")).isEqualTo(true);
    }

    @Test
    void inspectWpsFailsWithFormatUnsupported(@TempDir Path dir) throws Exception {
        Path file = DocumentFixtures.wpsDummy(dir);
        ToolOutput output = run(new DocumentInspectTool(dir.toString()).invoke(Map.of("path", file.toString())));
        assertThat(output.isSuccess()).isFalse();
        assertThat(dataOf(output).get("reason")).isEqualTo("FORMAT_UNSUPPORTED");
        assertThat(dataOf(output).get("message")).asString().contains("二期");
    }

    @Test
    void inspectEncryptedPdfFailsWithFileEncrypted(@TempDir Path dir) throws Exception {
        Path file = DocumentFixtures.encryptedPdf(dir);
        ToolOutput output = run(new DocumentInspectTool(dir.toString()).invoke(Map.of("path", file.toString())));
        assertThat(output.isSuccess()).isFalse();
        assertThat(dataOf(output).get("reason")).isEqualTo("FILE_ENCRYPTED");
    }

    @Test
    void readDocxParagraphsAndTables(@TempDir Path dir) throws Exception {
        Path file = DocumentFixtures.docx(dir);
        ToolOutput output = run(
                new DocumentReadTool(dir.toString()).invoke(Map.of("path", file.toString(), "tables", true)));
        assertThat(output.isSuccess()).isTrue();
        List<Map<String, Object>> paragraphs = ToolOutputs.asMapList(dataOf(output).get("paragraphs"));
        assertThat(paragraphs).hasSize(2);
        assertThat(paragraphs.get(0).get("text")).asString().contains("ALPHA-TOKEN");
        List<Map<String, Object>> tables = ToolOutputs.asMapList(dataOf(output).get("tables"));
        assertThat(tables.get(0).get("rowCount")).isEqualTo(2);
        assertThat(dataOf(output).get("pagesAvailable")).isEqualTo(false);
    }

    @Test
    void readDocxParagraphRange(@TempDir Path dir) throws Exception {
        Path file = DocumentFixtures.docx(dir);
        ToolOutput output = run(new DocumentReadTool(dir.toString())
                .invoke(Map.of("path", file.toString(), "paragraphs", List.of(1, 2))));
        List<Map<String, Object>> paragraphs = ToolOutputs.asMapList(dataOf(output).get("paragraphs"));
        assertThat(paragraphs).hasSize(1);
        assertThat(paragraphs.get(0).get("index")).isEqualTo(1);
    }

    @Test
    void readXlsxRangeWithCachedFormula(@TempDir Path dir) throws Exception {
        Path file = DocumentFixtures.xlsx(dir);
        ToolOutput output = run(new DocumentReadTool(dir.toString())
                .invoke(Map.of("path", file.toString(), "sheet", "Data", "range", "A1:B3")));
        assertThat(output.isSuccess()).isTrue();
        Map<String, Object> content = ToolOutputs.asMap(dataOf(output).get("content"));
        List<Map<String, Object>> rows = ToolOutputs.asMapList(content.get("rows"));
        assertThat(rows).hasSize(3);
        Map<String, Object> formulaRow = rows.get(2);
        List<Map<String, Object>> cells = ToolOutputs.asMapList(formulaRow.get("cells"));
        Map<String, Object> formulaCell = cells.stream().filter(cell -> "B3".equals(cell.get("ref"))).findFirst()
                .orElseThrow();
        assertThat(formulaCell.get("formula")).isEqualTo("SUM(B2:B2)");
        assertThat(formulaCell.get("valueType")).isEqualTo("cached");
        assertThat(formulaCell.get("value")).isEqualTo(3.0);
        assertThat(dataOf(output).get("formulaPolicy")).isEqualTo("cached");
    }

    @Test
    void readPdfMarksScannedPageUnrecognized(@TempDir Path dir) throws Exception {
        Path file = DocumentFixtures.pdf(dir);
        ToolOutput output = run(new DocumentReadTool(dir.toString()).invoke(Map.of("path", file.toString())));
        assertThat(output.isSuccess()).isTrue();
        List<Map<String, Object>> pages = ToolOutputs.asMapList(dataOf(output).get("pages"));
        assertThat(pages.get(0).get("text")).asString().contains("PDF-TOKEN");
        List<Map<String, Object>> unrecognized = ToolOutputs.asMapList(dataOf(output).get("unrecognizedRanges"));
        assertThat(unrecognized).hasSize(1);
        assertThat(unrecognized.get(0).get("pages")).isEqualTo(List.of(2));
    }

    @Test
    void readPdfMarksTableOptionUnsupported(@TempDir Path dir) throws Exception {
        Path file = DocumentFixtures.pdf(dir);
        ToolOutput output = run(new DocumentReadTool(dir.toString())
                .invoke(Map.of("path", file.toString(), "tables", true, "pages", List.of(1, 1))));
        assertThat(output.isSuccess()).isTrue();
        assertThat(dataOf(output)).doesNotContainKey("tables");
        List<Map<String, Object>> unsupported = ToolOutputs.asMapList(dataOf(output).get("unsupportedOptions"));
        assertThat(unsupported).anySatisfy(item -> {
            assertThat(item.get("option")).isEqualTo("tables");
            assertThat(String.valueOf(item.get("reason"))).contains("一期不提供");
        });
    }

    @Test
    void readPptxAndLegacyPpt(@TempDir Path dir) throws Exception {
        Path pptx = DocumentFixtures.pptxSplitRuns(dir);
        ToolOutput pptxOut = run(new DocumentReadTool(dir.toString()).invoke(Map.of("path", pptx.toString())));
        assertThat(pptxOut.isSuccess()).isTrue();
        assertThat(String.valueOf(pptxOut.getData())).contains("PPTX-TOKEN");

        Path ppt = DocumentFixtures.ppt(dir);
        ToolOutput pptOut = run(new DocumentReadTool(dir.toString()).invoke(Map.of("path", ppt.toString())));
        assertThat(pptOut.isSuccess()).isTrue();
        assertThat(String.valueOf(pptOut.getData())).contains("PPT-TOKEN");
    }

    @Test
    void readCsvFailsWithHint(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("data.csv");
        Files.write(file, "a,b\n1,2\n".getBytes(StandardCharsets.UTF_8));
        ToolOutput output = run(new DocumentReadTool(dir.toString()).invoke(Map.of("path", file.toString())));
        assertThat(output.isSuccess()).isFalse();
        assertThat(dataOf(output).get("reason")).isEqualTo("FORMAT_UNSUPPORTED");
        assertThat(dataOf(output).get("message")).asString().contains("read_file");
    }

    @Test
    void pathEscapeIsRejected(@TempDir Path dir) throws Exception {
        ToolOutput output = run(new DocumentReadTool(dir.toString()).invoke(Map.of("path", "../outside/sample.docx")));
        assertThat(output.isSuccess()).isFalse();
        assertThat(dataOf(output).get("reason")).isEqualTo("CONTENT_INVALID");
    }

    @Test
    void badParagraphRangeFailsWithContentInvalid(@TempDir Path dir) throws Exception {
        Path file = DocumentFixtures.docx(dir);
        ToolOutput output = run(new DocumentReadTool(dir.toString())
                .invoke(Map.of("path", file.toString(), "paragraphs", List.of(9, 3))));
        assertThat(output.isSuccess()).isFalse();
        assertThat(dataOf(output).get("reason")).isEqualTo("CONTENT_INVALID");
    }

    @Test
    void searchDocxLocatesParagraph(@TempDir Path dir) throws Exception {
        Path file = DocumentFixtures.docx(dir);
        ToolOutput output = run(
                new DocumentSearchTool(dir.toString()).invoke(Map.of("path", file.toString(), "query", "ALPHA-TOKEN")));
        assertThat(output.isSuccess()).isTrue();
        assertThat(dataOf(output).get("totalHits")).isEqualTo(1);
        List<Map<String, Object>> hits = ToolOutputs.asMapList(dataOf(output).get("hits"));
        Map<String, Object> location = ToolOutputs.asMap(hits.get(0).get("location"));
        assertThat(location.get("unit")).isEqualTo("paragraph");
        assertThat(location.get("index")).isEqualTo(0);
    }

    @Test
    void searchXlsxLocatesCell(@TempDir Path dir) throws Exception {
        Path file = DocumentFixtures.xlsx(dir);
        ToolOutput output = run(
                new DocumentSearchTool(dir.toString()).invoke(Map.of("path", file.toString(), "query", "widget")));
        assertThat(output.isSuccess()).isTrue();
        List<Map<String, Object>> hits = ToolOutputs.asMapList(dataOf(output).get("hits"));
        Map<String, Object> location = ToolOutputs.asMap(hits.get(0).get("location"));
        assertThat(location.get("sheet")).isEqualTo("Data");
        assertThat(location.get("ref")).isEqualTo("A2");
    }

    @Test
    void searchMaxResultsDoesNotChangeTotal(@TempDir Path dir) throws Exception {
        Path file = DocumentFixtures.docx(dir);
        ToolOutput output = run(new DocumentSearchTool(dir.toString())
                .invoke(Map.of("path", file.toString(), "query", "paragraph", "maxResults", 1)));
        assertThat(output.isSuccess()).isTrue();
        assertThat(dataOf(output).get("totalHits")).isEqualTo(2);
        assertThat(dataOf(output).get("returned")).isEqualTo(1);
        assertThat(dataOf(output).get("complete")).isEqualTo(false);
    }

    @Test
    void searchPdfLocatesPageAndLine(@TempDir Path dir) throws Exception {
        Path file = DocumentFixtures.pdf(dir);
        ToolOutput output = run(
                new DocumentSearchTool(dir.toString()).invoke(Map.of("path", file.toString(), "query", "PDF-TOKEN")));
        assertThat(output.isSuccess()).isTrue();
        List<Map<String, Object>> hits = ToolOutputs.asMapList(dataOf(output).get("hits"));
        Map<String, Object> location = ToolOutputs.asMap(hits.get(0).get("location"));
        assertThat(location.get("page")).isEqualTo(1);
    }
}
