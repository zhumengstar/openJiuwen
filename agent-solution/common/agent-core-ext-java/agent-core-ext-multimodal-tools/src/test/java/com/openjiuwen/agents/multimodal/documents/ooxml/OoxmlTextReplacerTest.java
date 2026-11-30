/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents.ooxml;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.multimodal.documents.DocumentFixtures;

import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackageAccess;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFHeader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Fidelity replacement tests: cross-run matches, per-part byte stability,
 * escaping, dry run and both dialects.
 *
 * @since 0.1.3
 */
class OoxmlTextReplacerTest {
    /**
     * Build one case-sensitive replacement instruction.
     *
     * @param search literal search text
     * @param with   replacement text
     * @return one replacement instruction
     */
    private static OoxmlTextReplacer.Replacement replace(String search, String with) {
        return new OoxmlTextReplacer.Replacement(search, with, true);
    }

    /**
     * Rewrite the source archive with the changed parts of one outcome.
     *
     * @param source  image source locator
     * @param target  target file to write
     * @param outcome replacement outcome to apply
     * @return the rewritten file path
     * @throws Exception when the zip rewrite fails
     */
    private static Path rewrite(Path source, Path target, OoxmlTextReplacer.Outcome outcome) throws Exception {
        Map<String, byte[]> changed = new LinkedHashMap<>();
        for (OoxmlTextReplacer.PartEdit edit : outcome.edits()) {
            changed.put(edit.partName(), edit.newBytes());
        }
        ZipRewriter.rewrite(source, target, changed);
        return target;
    }

    @Test
    void crossRunMatchReplacesBothOccurrences(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.docxSplitRuns(dir);
        Map<String, byte[]> parts = OoxmlTextReplacer.readCandidateParts(source, true);
        OoxmlTextReplacer.Outcome outcome = OoxmlTextReplacer.apply(parts,
                List.of(replace("Hello, world", "Greetings")), true, false);
        assertThat(outcome.totalMatched()).isEqualTo(2);
        Path edited = rewrite(source, dir.resolve("edited.docx"), outcome);
        try (XWPFDocument doc = new XWPFDocument(OPCPackage.open(edited.toFile(), PackageAccess.READ))) {
            assertThat(doc.getParagraphs().get(0).getText()).isEqualTo("Greetings! Greetings!");
        }
    }

    @Test
    void nonTargetPartsStayByteIdentical(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.docx(dir);
        Map<String, byte[]> parts = OoxmlTextReplacer.readCandidateParts(source, true);
        OoxmlTextReplacer.Outcome outcome = OoxmlTextReplacer.apply(parts, List.of(replace("ALPHA-TOKEN", "BETA")),
                true, false);
        assertThat(outcome.totalMatched()).isEqualTo(1);
        Path edited = rewrite(source, dir.resolve("edited.docx"), outcome);

        Map<String, byte[]> before = DocumentFixtures.unzip(source);
        Map<String, byte[]> after = DocumentFixtures.unzip(edited);
        assertThat(after.keySet()).isEqualTo(before.keySet());
        List<String> changedNames = outcome.edits().stream().map(OoxmlTextReplacer.PartEdit::partName).toList();
        assertThat(changedNames).containsExactly("word/document.xml");
        for (Map.Entry<String, byte[]> entry : before.entrySet()) {
            if (changedNames.contains(entry.getKey())) {
                assertThat(Arrays.equals(entry.getValue(), after.get(entry.getKey()))).isFalse();
            } else {
                assertThat(Arrays.equals(entry.getValue(), after.get(entry.getKey())))
                        .as("part %s must stay byte identical", entry.getKey()).isTrue();
            }
        }
    }

    @Test
    void headerPartIsCovered(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.docx(dir);
        Map<String, byte[]> parts = OoxmlTextReplacer.readCandidateParts(source, true);
        OoxmlTextReplacer.Outcome outcome = OoxmlTextReplacer.apply(parts, List.of(replace("HEADER-TOKEN", "HEAD-OK")),
                true, false);
        assertThat(outcome.totalMatched()).isEqualTo(1);
        assertThat(outcome.edits().get(0).partName()).startsWith("word/header");
        Path edited = rewrite(source, dir.resolve("edited.docx"), outcome);
        try (XWPFDocument doc = new XWPFDocument(OPCPackage.open(edited.toFile(), PackageAccess.READ))) {
            XWPFHeader header = doc.getHeaderList().get(0);
            assertThat(header.getText()).contains("HEAD-OK");
        }
    }

    @Test
    void dryRunCountsWithoutBytes(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.docxSplitRuns(dir);
        Map<String, byte[]> parts = OoxmlTextReplacer.readCandidateParts(source, true);
        OoxmlTextReplacer.Outcome outcome = OoxmlTextReplacer.apply(parts, List.of(replace("Hello, world", "X")), true,
                true);
        assertThat(outcome.totalMatched()).isEqualTo(2);
        assertThat(outcome.edits()).allSatisfy(edit -> assertThat(edit.newBytes()).isNull());
    }

    @Test
    void noMatchProducesNoEdits(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.docx(dir);
        Map<String, byte[]> parts = OoxmlTextReplacer.readCandidateParts(source, true);
        OoxmlTextReplacer.Outcome outcome = OoxmlTextReplacer.apply(parts, List.of(replace("DEFINITELY-ABSENT", "X")),
                true, false);
        assertThat(outcome.totalMatched()).isZero();
        assertThat(outcome.edits()).isEmpty();
    }

    @Test
    void caseInsensitiveModeMatches(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.docxSplitRuns(dir);
        Map<String, byte[]> parts = OoxmlTextReplacer.readCandidateParts(source, true);
        OoxmlTextReplacer.Outcome outcome = OoxmlTextReplacer.apply(parts,
                List.of(new OoxmlTextReplacer.Replacement("hello, WORLD", "ci", false)), true, false);
        assertThat(outcome.totalMatched()).isEqualTo(2);
    }

    @Test
    void replacementTextIsXmlEscaped(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.docx(dir);
        Map<String, byte[]> parts = OoxmlTextReplacer.readCandidateParts(source, true);
        OoxmlTextReplacer.Outcome outcome = OoxmlTextReplacer.apply(parts,
                List.of(replace("Second paragraph", "a < b & c > d \"q\" 's'")), true, false);
        Path edited = rewrite(source, dir.resolve("edited.docx"), outcome);
        try (XWPFDocument doc = new XWPFDocument(OPCPackage.open(edited.toFile(), PackageAccess.READ))) {
            assertThat(doc.getParagraphs().get(1).getText()).isEqualTo("a < b & c > d \"q\" 's'");
        }
    }

    @Test
    void edgeWhitespaceGetsPreserveAttribute(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.docx(dir);
        Map<String, byte[]> parts = OoxmlTextReplacer.readCandidateParts(source, true);
        OoxmlTextReplacer.Outcome outcome = OoxmlTextReplacer.apply(parts, List.of(replace("ALPHA-TOKEN", " PADDED ")),
                true, false);
        String part = new String(outcome.edits().get(0).newBytes(), StandardCharsets.UTF_8);
        assertThat(part).contains("xml:space=\"preserve\"");
        Path edited = rewrite(source, dir.resolve("edited.docx"), outcome);
        try (XWPFDocument doc = new XWPFDocument(OPCPackage.open(edited.toFile(), PackageAccess.READ))) {
            assertThat(doc.getParagraphs().get(0).getText()).endsWith(" PADDED ");
        }
    }

    @Test
    void pptxDialectReplacesAcrossRuns(@TempDir Path dir) throws Exception {
        Path source = DocumentFixtures.pptxSplitRuns(dir);
        Map<String, byte[]> parts = OoxmlTextReplacer.readCandidateParts(source, false);
        OoxmlTextReplacer.Outcome outcome = OoxmlTextReplacer.apply(parts,
                List.of(replace("Hello, world", "Greetings")), false, false);
        assertThat(outcome.totalMatched()).isEqualTo(1);
        assertThat(outcome.edits().get(0).partName()).startsWith("ppt/slides/slide");
        Path edited = rewrite(source, dir.resolve("edited.pptx"), outcome);
        try (XMLSlideShow show = new XMLSlideShow(OPCPackage.open(edited.toFile(), PackageAccess.READ))) {
            String slideText = show.getSlides().get(0).getShapes().stream()
                    .filter(shape -> shape instanceof org.apache.poi.xslf.usermodel.XSLFTextShape)
                    .map(shape -> ((org.apache.poi.xslf.usermodel.XSLFTextShape) shape).getText())
                    .reduce("", (a, b) -> a + b);
            assertThat(slideText).contains("Greetings! PPTX-TOKEN");
        }
    }
}
