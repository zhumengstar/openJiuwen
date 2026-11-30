/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Shared naming rules for browser-uploaded attachments.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.gateway.upload_storage} module. Documents and images
 * land in the same per-session {@code uploads} directory and must agree on how a browser-supplied
 * name becomes a path on disk, so the rules live here instead of being duplicated per attachment
 * kind.
 *
 * @since 0.2.5
 */
public final class UploadStorage {

    private UploadStorage() {
    }

    /**
     * Characters no mainstream filesystem accepts inside a name: ASCII control chars,
     * POSIX/Windows path separators, and the rest of the Windows-reserved punctuation. Everything
     * else — including non-ASCII letters — is kept.
     */
    private static final Pattern UNSAFE_FILENAME_CHARS =
            Pattern.compile("[\\x00-\\x1f\\x7f<>:\"/\\\\|?*]+");

    /**
     * Bidirectional overrides let a name render as a different extension than the one on disk
     * ({@code evil‮gnp.md} shows up as {@code evil.md}), so they are stripped even though a
     * filesystem would happily store them.
     */
    private static final Pattern BIDI_CONTROL_CHARS =
            Pattern.compile("[\u200e\u200f\u202a-\u202e\u2066-\u2069]");

    /**
     * Session ids are machine-generated ASCII and name a directory, so they keep the stricter
     * allowlist: anything unexpected collapses to an underscore.
     */
    private static final Pattern UNSAFE_SESSION_CHARS = Pattern.compile("[^A-Za-z0-9._-]+");

    private static final Set<String> WINDOWS_RESERVED_NAMES = Set.of(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9");

    /**
     * ext4/APFS/NTFS all cap a single name at 255 bytes. Budget in bytes rather than characters:
     * 180 CJK characters are 540 bytes and would be rejected.
     */
    private static final int MAX_FILENAME_BYTES = 180;

    private static final int MAX_SESSION_ID_CHARS = 120;

    /**
     * Turn a browser-supplied filename into a safe, still-readable name.
     *
     * <p>Only characters a filesystem rejects are replaced, so Unicode names (Chinese, Japanese,
     * accented Latin, ...) survive intact — the stored path keeps telling both the user and the
     * agent which file it is.
     *
     * @param filename raw name from the upload payload; directory parts are dropped
     * @param fallback name to use when nothing usable remains (e.g. {@code "document-1.md"})
     * @return a single path component safe to join onto the uploads directory
     * @since 0.2.5
     */
    public static String safeUploadFilename(String filename, String fallback) {
        String name = sanitizeName(filename);
        if (name.isEmpty()) {
            String sanitizedFallback = sanitizeName(fallback);
            name = sanitizedFallback.isEmpty() ? "upload" : sanitizedFallback;
        }
        return truncateFilenameBytes(name, MAX_FILENAME_BYTES);
    }

    /**
     * Return the directory name for a session's upload folder.
     *
     * @param sessionId session id (nullable)
     * @return sanitized directory name, never empty
     * @since 0.2.5
     */
    public static String safeSessionDirname(String sessionId) {
        String text = (sessionId == null || sessionId.isBlank()) ? "default" : sessionId.strip();
        if (text.isEmpty()) {
            text = "default";
        }
        String replaced = UNSAFE_SESSION_CHARS.matcher(text).replaceAll("_");
        return replaced.length() <= MAX_SESSION_ID_CHARS
                ? replaced
                : replaced.substring(0, MAX_SESSION_ID_CHARS);
    }

    /**
     * Return {@code path} or the first free {@code stem-N} variant beside it.
     *
     * @param path candidate path
     * @return {@code path} if it does not exist, otherwise the first free {@code stem-N} variant
     * @since 0.2.5
     */
    public static Path uniqueUploadPath(Path path) {
        if (!Files.exists(path)) {
            return path;
        }
        String fileName = path.getFileName().toString();
        int dot = fileName.lastIndexOf('.');
        String stem = dot > 0 ? fileName.substring(0, dot) : fileName;
        String suffix = dot > 0 ? fileName.substring(dot) : "";
        for (int index = 1; index < 1000; index++) {
            Path candidate = path.resolveSibling(stem + "-" + index + suffix);
            if (!Files.exists(candidate)) {
                return candidate;
            }
        }
        return path.resolveSibling(stem + "-overflow" + suffix);
    }

    /**
     * Strip directories and unsafe characters; return {@code ""} when nothing is left.
     */
    private static String sanitizeName(String filename) {
        if (filename == null) {
            return "";
        }
        String name = Paths.get(filename).getFileName().toString().strip();
        name = BIDI_CONTROL_CHARS.matcher(name).replaceAll("");
        name = UNSAFE_FILENAME_CHARS.matcher(name).replaceAll("_");
        // Windows silently drops trailing dots and spaces; strip them so the stored name matches
        // what every platform reports back.
        name = stripTrailing(name, ". ").strip();
        if (name.isEmpty() || name.equals(".") || name.equals("..")) {
            return "";
        }
        String stem = stemUpper(name);
        if (WINDOWS_RESERVED_NAMES.contains(stem)) {
            return "";
        }
        return name;
    }

    /**
     * Cap a name at {@code maxBytes} UTF-8 bytes, keeping its extension.
     */
    private static String truncateFilenameBytes(String name, int maxBytes) {
        if (name.getBytes(StandardCharsets.UTF_8).length <= maxBytes) {
            return name;
        }
        int dot = name.lastIndexOf('.');
        String suffix = dot > 0 ? name.substring(dot) : "";
        int suffixBytes = suffix.getBytes(StandardCharsets.UTF_8).length;
        if (suffixBytes >= maxBytes) {
            return truncateTextBytes(name, maxBytes);
        }
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String truncatedStem = truncateTextBytes(stem, maxBytes - suffixBytes);
        return truncatedStem.isEmpty() ? truncateTextBytes(name, maxBytes) : truncatedStem + suffix;
    }

    /**
     * Cut {@code text} to {@code maxBytes}, never splitting a UTF-8 sequence.
     */
    private static String truncateTextBytes(String text, int maxBytes) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return text;
        }
        // Walk back to the last valid UTF-8 boundary so decode never splits a sequence.
        int end = maxBytes;
        while (end > 0 && (bytes[end] & 0xC0) == 0x80) {
            end--;
        }
        return new String(bytes, 0, end, StandardCharsets.UTF_8);
    }

    private static String stripTrailing(String s, String chars) {
        int end = s.length();
        while (end > 0 && chars.indexOf(s.charAt(end - 1)) >= 0) {
            end--;
        }
        return end == s.length() ? s : s.substring(0, end);
    }

    private static String stemUpper(String name) {
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        return stem.toUpperCase(Locale.ROOT);
    }
}
