/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents.edit;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;
import com.openjiuwen.agents.multimodal.documents.ooxml.OoxmlTextReplacer;

import org.apache.poi.hslf.usermodel.HSLFShape;
import org.apache.poi.hslf.usermodel.HSLFSlide;
import org.apache.poi.hslf.usermodel.HSLFSlideShow;
import org.apache.poi.hslf.usermodel.HSLFTextParagraph;
import org.apache.poi.hslf.usermodel.HSLFTextRun;
import org.apache.poi.hslf.usermodel.HSLFTextShape;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Legacy ppt text replacement through HSLF with an honest full-rewrite save.
 *
 * <p>Unlike the docx fidelity path, saving a legacy ppt rewrites the whole file;
 * complex elements may be lost. The result facts always carry this boundary so the
 * model and callers see it.</p>
 *
 * @since 0.1.3
 */
public final class LegacyPptTextEditor {
    /**
     * Static legacy ppt editor; instantiation is not meaningful.
     */
    private LegacyPptTextEditor() {
    }

    /**
     * Replace text runs of a legacy ppt into a new version file.
     *
     * @param source       original ppt file, stays untouched
     * @param target       new version output path
     * @param replacements replacement instructions
     * @return edit facts with the full-rewrite boundary note
     * @throws ImageMaterialException with {@code FILE_INVALID} when the file cannot be processed
     */
    public static Map<String, Object> replaceText(Path source, Path target,
            List<OoxmlTextReplacer.Replacement> replacements) throws ImageMaterialException {
        int total = 0;
        try (POIFSFileSystem fs = new POIFSFileSystem(source.toFile(), true);
                HSLFSlideShow show = new HSLFSlideShow(fs)) {
            for (HSLFSlide slide : show.getSlides()) {
                for (HSLFShape shape : slide.getShapes()) {
                    if (shape instanceof HSLFTextShape textShape) {
                        total += replaceInShape(textShape, replacements);
                    }
                }
            }
            try (OutputStream out = Files.newOutputStream(target)) {
                show.write(out);
            }
        } catch (IOException | RuntimeException ex) {
            throw new ImageMaterialException(MaterialReasons.FILE_INVALID, "edit", "ppt 编辑失败（可能损坏）: " + ex.getMessage(),
                    ex);
        }
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("matched", total);
        facts.put("saveMode", "hslf-full-rewrite");
        facts.put("note", "旧版 .ppt 保存为 HSLF 全文件重写：复杂元素（动画、部分图形）可能丢失（L2 §4.5.1 边界）");
        return facts;
    }

    /**
     * Replace text in all runs of one shape.
     *
     * @param shape        text shape
     * @param replacements replacement instructions
     * @return replacements applied in this shape
     */
    private static int replaceInShape(HSLFTextShape shape, List<OoxmlTextReplacer.Replacement> replacements) {
        int count = 0;
        for (HSLFTextParagraph paragraph : shape.getTextParagraphs()) {
            for (HSLFTextRun run : paragraph.getTextRuns()) {
                count += replaceInRun(run, replacements);
            }
        }
        return count;
    }

    /**
     * Apply every replacement to the raw text of one run.
     *
     * @param run          text run to rewrite in place
     * @param replacements replacement instructions
     * @return replacements applied in this run
     */
    private static int replaceInRun(HSLFTextRun run, List<OoxmlTextReplacer.Replacement> replacements) {
        String text = run.getRawText();
        String replaced = text;
        int count = 0;
        for (OoxmlTextReplacer.Replacement replacement : replacements) {
            int before = countMatches(replaced, replacement);
            if (before > 0) {
                replaced = applyLiteral(replaced, replacement);
                count += before;
            }
        }
        if (!replaced.equals(text)) {
            run.setText(replaced);
        }
        return count;
    }

    /**
     * Count non-overlapping literal matches of one replacement.
     *
     * @param text        haystack
     * @param replacement instruction
     * @return match count
     */
    private static int countMatches(String text, OoxmlTextReplacer.Replacement replacement) {
        String haystack = replacement.isCaseSensitive() ? text : text.toLowerCase(Locale.ROOT);
        String needle = replacement.isCaseSensitive()
                ? replacement.search()
                : replacement.search().toLowerCase(Locale.ROOT);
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
     * Apply one literal replacement across a string.
     *
     * @param text        haystack
     * @param replacement instruction
     * @return the rewritten string
     */
    private static String applyLiteral(String text, OoxmlTextReplacer.Replacement replacement) {
        if (replacement.isCaseSensitive()) {
            return text.replace(replacement.search(), replacement.replace());
        }
        StringBuilder out = new StringBuilder();
        String lower = text.toLowerCase(Locale.ROOT);
        String needle = replacement.search().toLowerCase(Locale.ROOT);
        int from = 0;
        int idx = lower.indexOf(needle, from);
        while (idx >= 0) {
            out.append(text, from, idx).append(replacement.replace());
            from = idx + needle.length();
            idx = lower.indexOf(needle, from);
        }
        out.append(text.substring(from));
        return out.toString();
    }
}
