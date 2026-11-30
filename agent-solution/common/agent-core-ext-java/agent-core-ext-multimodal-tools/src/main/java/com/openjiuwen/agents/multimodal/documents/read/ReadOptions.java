/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.documents.read;

import com.openjiuwen.agents.multimodal.ImageMaterialException;
import com.openjiuwen.agents.multimodal.MaterialReasons;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Shared parsing of read/search option maps with explicit budget semantics.
 *
 * @since 0.1.3
 */
public final class ReadOptions {
    /**
     * Static option parsing utilities; instantiation is not meaningful.
     */
    private ReadOptions() {
    }

    /**
     * Read the item budget.
     *
     * @param options option map
     * @return configured or default max items
     */
    public static int maxItems(Map<String, Object> options) {
        return positiveOr(options, "maxItems", DocumentReaders.DEFAULT_MAX_ITEMS);
    }

    /**
     * Read the spreadsheet row budget.
     *
     * @param options option map
     * @return configured or default max rows
     */
    public static int maxRows(Map<String, Object> options) {
        return positiveOr(options, "maxRows", DocumentReaders.DEFAULT_MAX_ROWS);
    }

    /**
     * Read the PDF page budget.
     *
     * @param options option map
     * @return configured or default max pages
     */
    public static int maxPages(Map<String, Object> options) {
        return positiveOr(options, "maxPages", DocumentReaders.DEFAULT_MAX_PAGES);
    }

    /**
     * Read a positive int option with a default.
     *
     * @param options      option map
     * @param key          option key
     * @param defaultValue fallback
     * @return the effective value
     */
    private static int positiveOr(Map<String, Object> options, String key, int defaultValue) {
        Object raw = options == null ? null : options.get(key);
        if (raw instanceof Number number && number.intValue() > 0) {
            return number.intValue();
        }
        return defaultValue;
    }

    /**
     * Read a trimmed non-blank text option.
     *
     * @param options option map
     * @param key     option key
     * @return the text, or empty when absent or blank
     */
    public static Optional<String> text(Map<String, Object> options, String key) {
        Object raw = options == null ? null : options.get(key);
        if (raw == null) {
            return Optional.empty();
        }
        String value = String.valueOf(raw).trim();
        return value.isEmpty() ? Optional.empty() : Optional.of(value);
    }

    /**
     * Read a boolean option.
     *
     * @param options option map
     * @param key     option key
     * @return true when the option is truthy
     */
    public static boolean flag(Map<String, Object> options, String key) {
        Object raw = options == null ? null : options.get(key);
        return Boolean.TRUE.equals(raw) || "true".equalsIgnoreCase(String.valueOf(raw));
    }

    /**
     * Resolve a zero-based half-open item range against a total and a cap.
     *
     * @param options  option map
     * @param key      range option key holding {@code [start, end)}
     * @param total    total item count
     * @param maxItems budget applied to the range width
     * @return effective range with exclusive end
     * @throws ImageMaterialException with {@code CONTENT_INVALID} on malformed bounds
     */
    public static int[] range(Map<String, Object> options, String key, int total, int maxItems)
            throws ImageMaterialException {
        int[] requested = optionalRange(options, key);
        int start = requested.length == 0 ? 0 : requested[0];
        int end = requested.length == 0 ? total : requested[1];
        if (start < 0 || end < start || start > total) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "read",
                    key + " 范围非法: [" + start + "," + end + "), 总量 " + total);
        }
        return new int[]{start, Math.min(end, Math.min(total, start + maxItems))};
    }

    /**
     * Read a boolean option that defaults to true.
     *
     * @param options option map
     * @param key     option key
     * @return false only when the option is explicitly falsy
     */
    public static boolean flagDefaultTrue(Map<String, Object> options, String key) {
        Object raw = options == null ? null : options.get(key);
        if (raw == null) {
            return true;
        }
        if (raw instanceof Boolean isFlag) {
            return isFlag.booleanValue();
        }
        return !"false".equalsIgnoreCase(String.valueOf(raw).trim());
    }

    /**
     * Read an optional two element integer range option.
     *
     * @param options option map
     * @param key     range option key
     * @return the range as given, or a zero length array when absent
     * @throws ImageMaterialException with {@code CONTENT_INVALID} on malformed values
     */
    public static int[] optionalRange(Map<String, Object> options, String key) throws ImageMaterialException {
        Object raw = options == null ? null : options.get(key);
        if (raw == null) {
            return new int[0];
        }
        if (!(raw instanceof List<?> list) || list.size() != 2) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "read", key + " 必须是 [start, end] 两元素数组");
        }
        try {
            return new int[]{Integer.parseInt(String.valueOf(list.get(0)).trim()),
                    Integer.parseInt(String.valueOf(list.get(1)).trim())};
        } catch (NumberFormatException ex) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "read", key + " 元素必须是整数", ex);
        }
    }

    /**
     * Resolve a one-based inclusive PDF page range against a cap.
     *
     * @param options  option map
     * @param pageCount total page count
     * @param maxPages  budget applied to the range width
     * @return effective inclusive page bounds
     * @throws ImageMaterialException with {@code CONTENT_INVALID} on malformed bounds
     */
    public static int[] pageRange(Map<String, Object> options, int pageCount, int maxPages)
            throws ImageMaterialException {
        int[] requested = optionalRange(options, "pages");
        int start = requested.length == 0 ? 1 : requested[0];
        int end = requested.length == 0 ? pageCount : requested[1];
        if (start < 1 || end < start || start > pageCount) {
            throw new ImageMaterialException(MaterialReasons.CONTENT_INVALID, "read",
                    "pages 范围非法: [" + start + "," + end + "], 总页数 " + pageCount + "（页码从 1 开始）");
        }
        return new int[]{start, Math.min(end, Math.min(pageCount, start + maxPages - 1))};
    }
}
