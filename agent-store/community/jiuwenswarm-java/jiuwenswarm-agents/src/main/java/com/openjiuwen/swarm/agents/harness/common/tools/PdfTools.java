/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Page-level PDF reading tool.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.pdf_tools}.
 * Extracts the text layer of a PDF using Apache PDFBox (when available).
 * Supports page ranges so large documents can be read incrementally.
 * Pages without a text layer (scanned PDFs) are flagged so the model can
 * fall back to vision tools.
 */
public final class PdfTools {

    private static final Logger LOG = LoggerFactory.getLogger(PdfTools.class);

    static final int DEFAULT_MAX_CHARS = 50_000;
    private static final int MAX_CHARS_CEILING = 200_000;
    private static final int MAX_PAGES_PER_CALL = 100;

    private PdfTools() {
    }

    /** Immutable request DTO. Mirrors Python {@code ReadPdfRequest}. */
    public static final class ReadPdfRequest {
        private final String pdfPath;
        private final List<Integer> pages; // 1-based; null = all pages
        private final int maxChars;

        public ReadPdfRequest(String pdfPath, List<Integer> pages, int maxChars) {
            this.pdfPath = pdfPath;
            this.pages = pages;
            this.maxChars = maxChars;
        }

        public String getPdfPath() {
            return pdfPath;
        }

        public List<Integer> getPages() {
            return pages;
        }

        public int getMaxChars() {
            return maxChars;
        }
    }

    /**
     * Read the text content of a PDF file, optionally limited to specific pages.
     *
     * <p>Mirrors Python's {@code @tool read_pdf}.
     */
    @ToolDefinition(
            name = "read_pdf",
            description = "Read the text content of a PDF file, optionally limited to specific pages. "
                    + "Use this tool when a PDF file path is available and its content is needed. "
                    + "For large documents, first read page 1 to learn the structure and total "
                    + "page count, then read subsequent chunks with the `pages` parameter. "
                    + "Input: pdf_path (local file path), optional pages (e.g. 3, '1-5' or '1,3,8-10'), "
                    + "optional max_chars (default 50000). Pages without a text layer are reported "
                    + "as likely scanned images."
    )
    public static String readPdf(Map<String, Object> inputs) {
        try {
            ReadPdfRequest req = normalizeRequest(inputs);
            LOG.info("[read_pdf] path={} pages={} max_chars={}", req.getPdfPath(), req.getPages(), req.getMaxChars());
            return readPdfSync(req);
        } catch (Exception exc) {
            return "[ERROR]: read_pdf failed: " + exc.getMessage();
        }
    }

    // ---- Request normalization ----

    @SuppressWarnings("unchecked")
    static ReadPdfRequest normalizeRequest(Map<String, Object> inputs) {
        Object pathObj = inputs.get("pdf_path");
        if (pathObj == null || pathObj.toString().isEmpty()) {
            pathObj = inputs.get("path");
        }
        String pdfPath = pathObj != null ? pathObj.toString().trim() : "";
        if (pdfPath.isEmpty()) {
            throw new IllegalArgumentException("pdf_path cannot be empty.");
        }

        List<Integer> pages = parsePageRanges(inputs.get("pages"));

        int maxChars;
        try {
            Object mc = inputs.get("max_chars");
            if (mc == null) {
                maxChars = DEFAULT_MAX_CHARS;
            } else if (mc instanceof Number) {
                maxChars = ((Number) mc).intValue();
            } else {
                maxChars = Integer.parseInt(mc.toString());
            }
        } catch (NumberFormatException e) {
            maxChars = DEFAULT_MAX_CHARS;
        }
        maxChars = Math.max(1_000, Math.min(maxChars, MAX_CHARS_CEILING));

        return new ReadPdfRequest(pdfPath, pages, maxChars);
    }

    /**
     * Parse {@code pages} input into sorted unique 1-based page numbers.
     * Accepts an int (single page), a list of ints, or a string such as
     * {@code "1-5"}, {@code "1,3,8-10"}. Empty/null means all pages.
     */
    @SuppressWarnings("unchecked")
    static List<Integer> parsePageRanges(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean) {
            throw new IllegalArgumentException("pages must be a page number, list, or range string like '1-5,8'");
        }
        if (value instanceof Number) {
            int p = ((Number) value).intValue();
            if (p < 1) {
                throw new IllegalArgumentException("page numbers are 1-based, got: " + p);
            }
            return List.of(p);
        }
        if (value instanceof List) {
            Set<Integer> pages = new TreeSet<>();
            for (Object entry : (List<Object>) value) {
                List<Integer> parsed = parsePageRanges(entry);
                if (parsed != null) {
                    pages.addAll(parsed);
                }
            }
            return pages.isEmpty() ? null : new ArrayList<>(pages);
        }

        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return null;
        }
        Set<Integer> pages = new TreeSet<>();
        for (String part : text.split(",")) {
            part = part.trim();
            if (part.isEmpty()) {
                continue;
            }
            if (part.contains("-")) {
                int dash = part.indexOf('-');
                try {
                    int start = Integer.parseInt(part.substring(0, dash).trim());
                    int end = Integer.parseInt(part.substring(dash + 1).trim());
                    if (start < 1 || end < start) {
                        throw new IllegalArgumentException("Invalid page range: '" + part
                                + "' (pages are 1-based, start <= end)");
                    }
                    for (int i = start; i <= end; i++) {
                        pages.add(i);
                    }
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("Invalid page range: '" + part
                            + "'. Use forms like '1-5' or '3'.");
                }
            } else {
                try {
                    int page = Integer.parseInt(part);
                    if (page < 1) {
                        throw new IllegalArgumentException("page numbers are 1-based, got: " + page);
                    }
                    pages.add(page);
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException("Invalid page number: '" + part + "'");
                }
            }
        }
        return pages.isEmpty() ? null : new ArrayList<>(pages);
    }

    // ---- Path resolution ----

    static Path resolvePdfPath(String value) {
        String text = value != null ? value.trim() : "";
        if (text.isEmpty()) {
            throw new IllegalArgumentException("pdf_path cannot be empty");
        }
        Path path = Paths.get(text);
        if (!path.isAbsolute()) {
            // Relative paths anchor to the agent workspace
            Path workspace = getAgentWorkspaceDir();
            if (workspace != null) {
                path = workspace.resolve(path);
            }
        }
        try {
            path = path.toRealPath();
        } catch (Exception e) {
            // fall through — the existence check below will report the error
        }
        if (!Files.exists(path)) {
            throw new IllegalArgumentException("PDF file does not exist: " + path);
        }
        if (!Files.isRegularFile(path)) {
            throw new IllegalArgumentException("pdf_path is not a file: " + path);
        }
        String fileName = path.getFileName().toString();
        if (!fileName.toLowerCase().endsWith(".pdf")) {
            throw new IllegalArgumentException("read_pdf only accepts .pdf files, got: " + fileName);
        }
        return path;
    }

    private static Path getAgentWorkspaceDir() {
        try {
            return com.openjiuwen.swarm.common.Paths.getAgentWorkspaceDir();
        } catch (Throwable t) {
            return Paths.get(System.getProperty("user.home"));
        }
    }

    // ---- Core PDF reading ----

    static String readPdfSync(ReadPdfRequest req) {
        Path path = resolvePdfPath(req.getPdfPath());

        // TODO: Use Apache PDFBox (org.apache.pdfbox:pdfbox) to extract text.
        // The dependency is not yet declared in pom.xml. When added, use:
        //   PDDocument.load(path.toFile())
        //   PDFTextStripper stripper = new PDFTextStripper();
        //   stripper.setStartPage(pageNum); stripper.setEndPage(pageNum);
        // For now, return a stub indicating PDFBox is not available.
        LOG.warn("[read_pdf] Apache PDFBox not yet available — returning stub. path={}", path);
        return "[ERROR]: read_pdf failed: PDF text extraction requires Apache PDFBox dependency "
                + "(not yet configured). File: " + path.getFileName();
    }

    // ---- Helpers ----

    static String formatPageList(List<Integer> pages) {
        if (pages == null || pages.isEmpty()) {
            return "";
        }
        List<Integer> ordered = new ArrayList<>(new LinkedHashSet<>(pages));
        Collections.sort(ordered);
        List<String> parts = new ArrayList<>();
        int start = ordered.get(0);
        int prev = start;
        for (int i = 1; i < ordered.size(); i++) {
            int page = ordered.get(i);
            if (page == prev + 1) {
                prev = page;
                continue;
            }
            parts.add(start == prev ? String.valueOf(start) : start + "-" + prev);
            start = prev = page;
        }
        parts.add(start == prev ? String.valueOf(start) : start + "-" + prev);
        return String.join(",", parts);
    }
}
