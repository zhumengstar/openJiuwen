/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.provider;

import com.openjiuwen.core.sysop.protocal.BaseFsProtocal;
import com.openjiuwen.core.sysop.protocal.BaseFsProtocal.LineRange;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Client-side {@code head} / {@code tail} / {@code lineRange} selection with the same semantics as core
 * providers: line terminators are kept, {@code 0} means "not specified" and an invalid range yields nothing.
 *
 * @param head first lines to keep, or {@code null}
 * @param tail last lines to keep, or {@code null}
 * @param lineRange 1-based inclusive range, or {@code null}
 * @since 0.1.3
 */
record TextSelection(Integer head, Integer tail, LineRange lineRange) {
    static TextSelection of(Integer head, Integer tail, LineRange lineRange) {
        return new TextSelection(head != null && head == 0 ? null : head, tail != null && tail == 0 ? null : tail,
                lineRange);
    }

    boolean isEmpty() {
        return head == null && tail == null && lineRange == null;
    }

    Optional<String> validate(String mode) {
        if (BaseFsProtocal.MODE_BYTES.equals(mode) && !isEmpty()) {
            return Optional.of("Parameters 'head', 'tail', and 'line_range' are only supported in text mode");
        }
        List<String> specified = new ArrayList<>();
        if (head != null) {
            specified.add("head");
        }
        if (tail != null) {
            specified.add("tail");
        }
        if (lineRange != null) {
            specified.add("line_range");
        }
        if (specified.size() > 1) {
            return Optional.of(String.join(" and ", specified) + " cannot be specified simultaneously");
        }
        return Optional.empty();
    }

    String apply(String content) {
        List<String> lines = splitLines(content);
        List<String> selected;
        if (tail != null) {
            selected = tail < 0 ? List.of() : lines.subList(Math.max(0, lines.size() - tail), lines.size());
        } else if (head != null) {
            selected = head < 0 ? List.of() : lines.subList(0, Math.min(lines.size(), head));
        } else if (lineRange != null) {
            selected = range(lines);
        } else {
            selected = lines;
        }
        return String.join("", selected);
    }

    static List<String> splitLines(String content) {
        List<String> lines = new ArrayList<>();
        int start = 0;
        while (start < content.length()) {
            int end = content.indexOf('\n', start);
            int next = end < 0 ? content.length() : end + 1;
            lines.add(content.substring(start, next));
            start = next;
        }
        return lines;
    }

    private List<String> range(List<String> lines) {
        int start = lineRange.startLine();
        int end = lineRange.endLine();
        if (start <= 0 || end <= 0 || start > end || start > lines.size()) {
            return List.of();
        }
        return lines.subList(start - 1, Math.min(lines.size(), end));
    }
}
