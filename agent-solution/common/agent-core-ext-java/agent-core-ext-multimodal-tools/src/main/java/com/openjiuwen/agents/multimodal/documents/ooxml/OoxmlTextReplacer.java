/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents.ooxml;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Fidelity text replacement inside OOXML parts (docx and pptx dialects).
 *
 * <p>Operates at XML string level: only the character data of {@code <w:t>}/{@code <a:t>}
 * segments touched by a match is rewritten, everything else in the part keeps its
 * exact bytes. Matches spanning multiple runs are found on the concatenated
 * paragraph text; the replacement lands in the first affected run, later runs are
 * emptied, and run properties stay untouched. Matches never cross paragraph
 * boundaries, mirroring Word search semantics. The jiuwenswarm docx-pro skill
 * proved this approach; this is an independent implementation of the same idea.</p>
 *
 * @since 0.1.3
 */
public final class OoxmlTextReplacer {
    private static final String[] WORD_TAGS = {"<w:p", "</w:p>", "<w:t", "</w:t>"};
    private static final String[] SLIDE_TAGS = {"<a:p", "</a:p>", "<a:t", "</a:t>"};
    private static final String PRESERVE_ATTR = " xml:space=\"preserve\"";

    /**
     * Static OOXML fidelity replacer; instantiation is not meaningful.
     */
    private OoxmlTextReplacer() {
    }

    /**
     * One search/replace instruction.
     *
     * @param search          literal text to find, non-empty
     * @param replace         replacement text, empty deletes the match
     * @param isCaseSensitive whether matching is case sensitive
     */
    public record Replacement(String search, String replace, boolean isCaseSensitive) {

        /**
         * Validate the search text.
         */
        public Replacement {
            if (search == null || search.isEmpty()) {
                throw new IllegalArgumentException("search must not be empty");
            }
            if (replace == null) {
                replace = "";
            }
        }
    }

    /**
     * One changed part.
     *
     * @param partName zip entry name
     * @param newBytes rewritten part bytes, null in dry run
     * @param matched  number of replacements applied in this part
     */
    public record PartEdit(String partName, byte[] newBytes, int matched) {
    }

    /**
     * Aggregated replacement outcome.
     *
     * @param edits        changed parts in deterministic order
     * @param totalMatched total replacements across all parts
     */
    public record Outcome(List<PartEdit> edits, int totalMatched) {
    }

    /** Mutable match counter passed through the scan. */
    private static final class Counter {
        private int value;
    }

    /**
     * One scan step of {@link #collectSegments}.
     *
     * @param segment      parsed text node, empty when the candidate was skipped
     * @param nextIndex    index to resume scanning from
     * @param isTerminated true when scanning must stop
     */
    private record SegmentScan(Optional<Segment> segment, int nextIndex, boolean isTerminated) {
    }

    /** Mutable text segment descriptor of one run text node. */
    private static final class Segment {
        private int tagStart;
        private int openEnd;
        private int innerStart;
        private int innerEnd;
        private String text = "";
        private int concatStart;
        private int concatEnd;
    }

    /**
     * Tell whether a zip entry participates in text replacement.
     *
     * @param partName zip entry name
     * @param isDocx   true for the Word dialect, false for slides
     * @return true when the part carries replaceable text
     */
    public static boolean isCandidatePart(String partName, boolean isDocx) {
        if (isDocx) {
            return "word/document.xml".equals(partName) || "word/footnotes.xml".equals(partName)
                    || "word/endnotes.xml".equals(partName)
                    || (partName.startsWith("word/header") && partName.endsWith(".xml"))
                    || (partName.startsWith("word/footer") && partName.endsWith(".xml"));
        }
        return partName.startsWith("ppt/slides/slide") && partName.endsWith(".xml");
    }

    /**
     * Read all candidate parts of an OOXML file.
     *
     * @param file   source document
     * @param isDocx true for the Word dialect
     * @return part name to bytes in deterministic order
     * @throws ImageMaterialException with {@code FILE_INVALID} when the container cannot be read
     */
    public static Map<String, byte[]> readCandidateParts(Path file, boolean isDocx) throws ImageMaterialException {
        Map<String, byte[]> parts = new TreeMap<>();
        try (ZipFile zip = new ZipFile(file.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory() || !isCandidatePart(entry.getName(), isDocx)) {
                    continue;
                }
                parts.put(entry.getName(), drain(zip.getInputStream(entry)));
            }
        } catch (IOException ex) {
            throw new ImageMaterialException(MaterialReasons.FILE_INVALID, "read", "OOXML 容器不可读: " + ex.getMessage(),
                    ex);
        }
        return parts;
    }

    /**
     * Apply replacements over pre-read candidate parts.
     *
     * @param parts        candidate parts
     * @param replacements instructions in application order
     * @param isDocx       true for the Word dialect
     * @param isDryRun     when true no bytes are produced, only counts
     * @return outcome with changed parts and counts
     */
    public static Outcome apply(Map<String, byte[]> parts, List<Replacement> replacements, boolean isDocx,
            boolean isDryRun) {
        List<PartEdit> edits = new ArrayList<>();
        int total = 0;
        for (Map.Entry<String, byte[]> entry : new TreeMap<>(parts).entrySet()) {
            String xml = new String(entry.getValue(), StandardCharsets.UTF_8);
            Counter counter = new Counter();
            for (Replacement replacement : replacements) {
                xml = replaceOne(xml, replacement, isDocx, counter);
            }
            if (counter.value > 0) {
                total += counter.value;
                byte[] bytes = isDryRun ? null : xml.getBytes(StandardCharsets.UTF_8);
                edits.add(new PartEdit(entry.getKey(), bytes, counter.value));
            }
        }
        return new Outcome(edits, total);
    }

    /**
     * Apply one replacement across all paragraphs of an XML part.
     *
     * @param xml         part content
     * @param replacement instruction
     * @param isDocx      true for the Word dialect
     * @param counter     match counter to increment
     * @return rewritten part content
     */
    private static String replaceOne(String xml, Replacement replacement, boolean isDocx, Counter counter) {
        String[] tags = isDocx ? WORD_TAGS : SLIDE_TAGS;
        StringBuilder out = new StringBuilder(xml.length() + 64);
        int cursor = 0;
        int start = findParagraphStart(xml, cursor, tags[0]);
        while (start >= 0) {
            int end = xml.indexOf(tags[1], start);
            if (end < 0) {
                break;
            }
            end += tags[1].length();
            out.append(xml, cursor, start);
            out.append(replaceInParagraph(xml.substring(start, end), replacement, tags[2], tags[3], counter));
            cursor = end;
            start = findParagraphStart(xml, cursor, tags[0]);
        }
        out.append(xml, cursor, xml.length());
        return out.toString();
    }

    /**
     * Find the next non-self-closing paragraph open tag.
     *
     * @param xml     part content
     * @param from    search start offset
     * @param openTag paragraph open tag prefix
     * @return start offset, or -1 when absent
     */
    private static int findParagraphStart(String xml, int from, String openTag) {
        int idx = xml.indexOf(openTag, from);
        while (idx >= 0) {
            int next = idx + openTag.length();
            if (next >= xml.length()) {
                return -1;
            }
            char delimiter = xml.charAt(next);
            boolean isCandidate = delimiter == ' ' || delimiter == '>' || delimiter == '/' || delimiter == '\t'
                    || delimiter == '\r' || delimiter == '\n';
            int gt = xml.indexOf('>', idx);
            boolean isSelfClosing = isCandidate && gt > idx && xml.charAt(gt - 1) == '/';
            if (isCandidate && !isSelfClosing) {
                return idx;
            }
            idx = xml.indexOf(openTag, gt > idx && isCandidate ? gt + 1 : idx + 1);
        }
        return -1;
    }

    /**
     * Replace matches inside one paragraph fragment.
     *
     * @param paragraph paragraph XML fragment
     * @param replacement instruction
     * @param textOpen  text node open tag prefix
     * @param textClose text node close tag
     * @param counter   match counter
     * @return rewritten paragraph fragment
     */
    private static String replaceInParagraph(String paragraph, Replacement replacement, String textOpen,
            String textClose, Counter counter) {
        List<Segment> segments = collectSegments(paragraph, textOpen, textClose);
        if (segments.isEmpty()) {
            return paragraph;
        }
        String concat = concatenate(segments);
        List<int[]> matches = findMatches(concat, replacement);
        if (matches.isEmpty()) {
            return paragraph;
        }
        counter.value += matches.size();
        boolean[] dropped = new boolean[concat.length()];
        Map<Integer, NavigableMap<Integer, String>> inserts = planEdits(segments, matches, replacement, dropped);
        return rebuildParagraph(paragraph, segments, concat, dropped, inserts);
    }

    /**
     * Collect text node segments of a paragraph.
     *
     * @param paragraph paragraph fragment
     * @param textOpen  text node open tag prefix
     * @param textClose text node close tag
     * @return segments in document order
     */
    private static List<Segment> collectSegments(String paragraph, String textOpen, String textClose) {
        List<Segment> segments = new ArrayList<>();
        int idx = paragraph.indexOf(textOpen);
        while (idx >= 0) {
            SegmentScan scan = scanSegment(paragraph, textOpen, textClose, idx);
            if (scan.isTerminated()) {
                break;
            }
            scan.segment().ifPresent(segments::add);
            idx = scan.nextIndex();
        }
        return segments;
    }

    /**
     * Scan one text node occurrence starting at a candidate open tag.
     *
     * @param paragraph paragraph fragment
     * @param textOpen  text node open tag prefix
     * @param textClose text node close tag
     * @param idx       candidate open tag index
     * @return the parsed segment with the resume index, or a termination marker
     */
    private static SegmentScan scanSegment(String paragraph, String textOpen, String textClose, int idx) {
        int next = idx + textOpen.length();
        if (next >= paragraph.length() || !isTextTagDelimiter(paragraph.charAt(next))) {
            return new SegmentScan(Optional.empty(), paragraph.indexOf(textOpen, idx + 1), false);
        }
        int gt = paragraph.indexOf('>', idx);
        if (gt < 0) {
            return new SegmentScan(Optional.empty(), idx, true);
        }
        if (paragraph.charAt(gt - 1) == '/') {
            return new SegmentScan(Optional.empty(), paragraph.indexOf(textOpen, gt + 1), false);
        }
        int close = paragraph.indexOf(textClose, gt + 1);
        if (close < 0) {
            return new SegmentScan(Optional.empty(), idx, true);
        }
        Segment segment = new Segment();
        segment.tagStart = idx;
        segment.openEnd = gt + 1;
        segment.innerStart = gt + 1;
        segment.innerEnd = close;
        segment.text = decodeXml(paragraph.substring(gt + 1, close));
        return new SegmentScan(Optional.of(segment), paragraph.indexOf(textOpen, close + textClose.length()), false);
    }

    /**
     * Tell whether a character can follow a text node open tag prefix.
     *
     * @param c character after the prefix
     * @return true for tag delimiters
     */
    private static boolean isTextTagDelimiter(char c) {
        return c == ' ' || c == '>' || c == '/' || c == '\t' || c == '\r' || c == '\n';
    }

    /**
     * Concatenate decoded segment texts and record their spans.
     *
     * @param segments segments to concatenate
     * @return the paragraph plain text
     */
    private static String concatenate(List<Segment> segments) {
        StringBuilder builder = new StringBuilder();
        for (Segment segment : segments) {
            segment.concatStart = builder.length();
            builder.append(segment.text);
            segment.concatEnd = builder.length();
        }
        return builder.toString();
    }

    /**
     * Find all non-overlapping literal matches.
     *
     * @param concat      paragraph plain text
     * @param replacement instruction
     * @return match spans in order
     */
    private static List<int[]> findMatches(String concat, Replacement replacement) {
        String haystack = replacement.isCaseSensitive() ? concat : concat.toLowerCase(Locale.ROOT);
        String needle = replacement.isCaseSensitive()
                ? replacement.search()
                : replacement.search().toLowerCase(Locale.ROOT);
        List<int[]> matches = new ArrayList<>();
        int from = 0;
        while (true) {
            int idx = haystack.indexOf(needle, from);
            if (idx < 0) {
                return matches;
            }
            matches.add(new int[]{idx, idx + needle.length()});
            from = idx + needle.length();
        }
    }

    /**
     * Mark dropped characters and schedule replacement inserts per segment.
     *
     * @param segments    paragraph segments
     * @param matches     match spans
     * @param replacement instruction
     * @param dropped     mask to fill
     * @return segment index to ordered local insert positions
     */
    private static Map<Integer, NavigableMap<Integer, String>> planEdits(List<Segment> segments, List<int[]> matches,
            Replacement replacement, boolean[] dropped) {
        Map<Integer, NavigableMap<Integer, String>> inserts = new HashMap<>();
        for (int[] match : matches) {
            for (int i = match[0]; i < match[1]; i++) {
                dropped[i] = true;
            }
            int segIdx = segmentIndexAt(segments, match[0]);
            Segment segment = segments.get(segIdx);
            inserts.computeIfAbsent(segIdx, k -> new TreeMap<>()).put(match[0] - segment.concatStart,
                    replacement.replace());
        }
        return inserts;
    }

    /**
     * Locate the segment containing a concatenated text position.
     *
     * @param segments paragraph segments
     * @param position  position in the concatenated text
     * @return segment index
     */
    private static int segmentIndexAt(List<Segment> segments, int position) {
        for (int i = 0; i < segments.size(); i++) {
            Segment segment = segments.get(i);
            if (position >= segment.concatStart && position < segment.concatEnd) {
                return i;
            }
        }
        return segments.size() - 1;
    }

    /**
     * Splice rebuilt segment contents back into the paragraph fragment.
     *
     * @param paragraph original fragment
     * @param segments  collected segments
     * @param concat    concatenated plain text
     * @param dropped   dropped character mask
     * @param inserts   scheduled inserts per segment
     * @return rewritten fragment
     */
    private static String rebuildParagraph(String paragraph, List<Segment> segments, String concat, boolean[] dropped,
            Map<Integer, NavigableMap<Integer, String>> inserts) {
        StringBuilder out = new StringBuilder(paragraph);
        for (int k = segments.size() - 1; k >= 0; k--) {
            Segment segment = segments.get(k);
            NavigableMap<Integer, String> ops = inserts.get(k);
            if (ops == null && !hasDropped(dropped, segment)) {
                continue;
            }
            String rebuilt = rebuildSegmentText(concat, segment, dropped, ops);
            out.replace(segment.innerStart, segment.innerEnd, escapeXml(rebuilt));
            boolean isPreserveNeeded = isEdgeWhitespace(rebuilt);
            String openTag = paragraph.substring(segment.tagStart, segment.openEnd - 1);
            if (isPreserveNeeded && !openTag.contains("xml:space")) {
                out.replace(segment.tagStart, segment.openEnd - 1, openTag + PRESERVE_ATTR);
            }
        }
        return out.toString();
    }

    /**
     * Tell whether a segment contains dropped characters.
     *
     * @param dropped mask
     * @param segment segment span
     * @return true when any character is dropped
     */
    private static boolean hasDropped(boolean[] dropped, Segment segment) {
        for (int i = segment.concatStart; i < segment.concatEnd; i++) {
            if (dropped[i]) {
                return true;
            }
        }
        return false;
    }

    /**
     * Rebuild one segment text with drops and inserts applied.
     *
     * @param concat  concatenated plain text
     * @param segment segment span
     * @param dropped dropped mask
     * @param ops     ordered local inserts, may be null
     * @return rebuilt decoded text
     */
    private static String rebuildSegmentText(String concat, Segment segment, boolean[] dropped,
            NavigableMap<Integer, String> ops) {
        StringBuilder builder = new StringBuilder();
        for (int i = segment.concatStart; i < segment.concatEnd; i++) {
            if (ops != null) {
                String insert = ops.get(i - segment.concatStart);
                if (insert != null) {
                    builder.append(insert);
                }
            }
            if (!dropped[i]) {
                builder.append(concat.charAt(i));
            }
        }
        return builder.toString();
    }

    /**
     * Tell whether rebuilt text needs the xml:space preserve attribute.
     *
     * @param text rebuilt text
     * @return true when it starts or ends with whitespace
     */
    private static boolean isEdgeWhitespace(String text) {
        return !text.isEmpty()
                && (Character.isWhitespace(text.charAt(0)) || Character.isWhitespace(text.charAt(text.length() - 1)));
    }

    /**
     * Escape the five XML predefined entities.
     *
     * @param text decoded text
     * @return escaped text
     */
    private static String escapeXml(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'",
                "&apos;");
    }

    /**
     * Decode XML entities: the five predefined ones plus numeric references.
     *
     * @param text escaped text
     * @return decoded text; unknown entities stay literal
     */
    private static String decodeXml(String text) {
        if (text.indexOf('&') < 0) {
            return text;
        }
        StringBuilder builder = new StringBuilder(text.length());
        int i = 0;
        while (i < text.length()) {
            char c = text.charAt(i);
            if (c != '&') {
                builder.append(c);
                i++;
                continue;
            }
            int semi = text.indexOf(';', i + 1);
            if (semi < 0 || semi - i > 10) {
                builder.append(c);
                i++;
                continue;
            }
            Optional<String> decoded = decodeEntityBody(text.substring(i + 1, semi));
            if (decoded.isEmpty()) {
                builder.append(c);
                i++;
                continue;
            }
            builder.append(decoded.get());
            i = semi + 1;
        }
        return builder.toString();
    }

    /**
     * Decode one entity body without the ampersand and semicolon.
     *
     * @param body entity body such as {@code amp} or {@code #65} or {@code x41}
     * @return decoded text, or empty when the entity is unknown
     */
    private static Optional<String> decodeEntityBody(String body) {
        switch (body) {
            case "amp" :
                return Optional.of("&");
            case "lt" :
                return Optional.of("<");
            case "gt" :
                return Optional.of(">");
            case "quot" :
                return Optional.of("\"");
            case "apos" :
                return Optional.of("'");
            default :
                break;
        }
        try {
            int codePoint;
            if (body.length() > 2 && (body.charAt(1) == 'x' || body.charAt(1) == 'X') && body.charAt(0) == '#') {
                codePoint = Integer.parseInt(body.substring(2), 16);
            } else if (body.length() > 1 && body.charAt(0) == '#') {
                codePoint = Integer.parseInt(body.substring(1), 10);
            } else {
                return Optional.empty();
            }
            if (codePoint < 0 || codePoint > Character.MAX_CODE_POINT) {
                return Optional.empty();
            }
            return Optional.of(new String(Character.toChars(codePoint)));
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }
    }

    /**
     * Drain an input stream fully.
     *
     * @param in stream to read
     * @return all bytes
     * @throws IOException when reading fails
     */
    private static byte[] drain(InputStream in) throws IOException {
        try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            stream.transferTo(out);
            return out.toByteArray();
        }
    }
}
