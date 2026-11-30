/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Workspace path guard and glob matching shared by file-style tools.
 *
 * <ul>
 * <li>Real-path guard: on top of the lexical check, the real path of the nearest existing ancestor
 * must stay under the real path of the root, which stops escapes through symbolic links and Windows
 * directory junctions, including for files that do not exist yet.</li>
 * <li>Paths shown to the model are forward-slash relative paths; error text has the absolute root
 * replaced.</li>
 * <li>Glob patterns compile to a regex over the forward-slash relative path: {@code *} stays within one
 * directory, {@code **}/ matches zero or more directories.</li>
 * </ul>
 *
 * @since 0.1.3
 */
public final class WorkspacePaths {
    private static final boolean IS_WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT)
            .contains("win");

    private WorkspacePaths() {
    }

    /**
     * Whether the real location of the target stays under the root. The target may not exist yet; the
     * nearest existing ancestor decides.
     *
     * @param root workspace root (absolute, normalized)
     * @param target target path that already passed the lexical check
     * @return true when the real path is under the root; a missing root falls back to the lexical check
     */
    public static boolean isRealPathInside(final Path root, final Path target) {
        Path realRoot;
        try {
            realRoot = root.toRealPath();
        } catch (IOException ex) {
            return target.toAbsolutePath().normalize().startsWith(root);
        }
        Path probe = target.toAbsolutePath().normalize();
        while (probe != null && !Files.exists(probe, LinkOption.NOFOLLOW_LINKS)) {
            probe = probe.getParent();
        }
        if (probe == null) {
            return false;
        }
        try {
            return probe.toRealPath().startsWith(realRoot);
        } catch (IOException ex) {
            return false;
        }
    }

    /**
     * Relative path text with forward slashes.
     *
     * @param root base root
     * @param target target path
     * @return forward-slash relative path
     */
    public static String relative(final Path root, final Path target) {
        return root.relativize(target.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    /**
     * Removes the absolute root from error text (both separator styles).
     *
     * @param message original error text
     * @param root workspace root
     * @return sanitized text
     */
    public static String sanitize(final String message, final Path root) {
        if (message == null) {
            return "";
        }
        String text = message;
        String nativeRoot = root.toString();
        for (String prefix : new String[] {nativeRoot + java.io.File.separator, nativeRoot + "/", nativeRoot + "\\",
            nativeRoot.replace('\\', '/') + "/", nativeRoot}) {
            text = text.replace(prefix, "");
        }
        return text;
    }

    /**
     * Compiles a glob into a regex over forward-slash relative paths.
     *
     * @param glob glob pattern (supports *, **, ?, {a,b}, [...])
     * @return compiled regex (case-insensitive on Windows)
     */
    public static Pattern compileGlob(final String glob) {
        String pattern = glob.replace('\\', '/');
        while (pattern.startsWith("./")) {
            pattern = pattern.substring(2);
        }
        StringBuilder regex = new StringBuilder();
        int braceDepth = 0;
        for (int i = 0; i < pattern.length(); i++) {
            char ch = pattern.charAt(i);
            switch (ch) {
                case '*':
                    i = appendStar(pattern, i, regex);
                    break;
                case '?':
                    regex.append("[^/]");
                    break;
                case '{':
                    braceDepth++;
                    regex.append("(?:");
                    break;
                case '}':
                    regex.append(braceDepth > 0 ? ")" : "\\}");
                    braceDepth = Math.max(0, braceDepth - 1);
                    break;
                case ',':
                    regex.append(braceDepth > 0 ? "|" : ",");
                    break;
                case '[':
                    i = appendCharClass(pattern, i, regex);
                    break;
                default:
                    if ("\\.^$+()|".indexOf(ch) >= 0) {
                        regex.append('\\');
                    }
                    regex.append(ch);
            }
        }
        return IS_WINDOWS ? Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
                : Pattern.compile(regex.toString());
    }

    // `**` (with its trailing slash) matches any number of directories, `*` stays inside one segment
    private static int appendStar(final String pattern, final int index, final StringBuilder regex) {
        if (index + 1 < pattern.length() && pattern.charAt(index + 1) == '*') {
            boolean slashFollows = index + 2 < pattern.length() && pattern.charAt(index + 2) == '/';
            regex.append(slashFollows ? "(?:.*/)?" : ".*");
            return index + (slashFollows ? 2 : 1);
        }
        regex.append("[^/]*");
        return index;
    }

    // `[...]` / `[!...]` character class; a lone `[` is literal
    private static int appendCharClass(final String pattern, final int index, final StringBuilder regex) {
        int close = pattern.indexOf(']', index + 1);
        if (close <= index + 1) {
            regex.append("\\[");
            return index;
        }
        String body = pattern.substring(index + 1, close).replace("\\", "\\\\");
        regex.append('[').append(body.startsWith("!") ? "^" + body.substring(1) : body).append(']');
        return close;
    }
}
