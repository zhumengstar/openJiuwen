/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.workspace;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds path words in a shell command line that leave a workspace.
 *
 * <p>Words are split on whitespace with quotes honoured; operator characters at word edges are
 * dropped, {@code --opt=value} contributes its value, URLs are not paths and {@code ~} counts as
 * outside (the shell expands it to the home directory). A word that resolves outside the workspace,
 * lexically or through a symbolic link / junction, is reported.</p>
 *
 * <p>{@code /x} is a switch only when the line runs in cmd.exe. On Linux it is a root path; on
 * Windows the core shell operation hands any line containing a POSIX command
 * ({@code LocalShellOperation.POSIX_COMMANDS}) to Git Bash, where {@code /c} is the C drive.</p>
 *
 * @since 0.1.3
 */
public final class ShellCommandPaths {
    private static final boolean IS_WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT)
            .contains("win");

    /** cmd.exe switches such as /b, /s, /ad, /a:h, /o:n (one or two letters, optional :value). */
    private static final Pattern WINDOWS_SWITCH = Pattern.compile("^/[A-Za-z?]{1,2}(?:[:=][^/\\\\]*)?$");
    private static final Pattern DRIVE_PREFIX = Pattern.compile("^[A-Za-z]:.*");
    private static final Pattern OPERATOR_EDGES = Pattern.compile("^[<>|&;()]+|[<>|&;()]+$");
    private static final Pattern SEGMENT_SPLIT = Pattern.compile("\\|\\||&&|[|;&]");

    /** Heredoc start: {@code <<EOF}, {@code <<-'EOF'}, {@code << "EOF"}. */
    private static final Pattern HEREDOC_MARKER = Pattern.compile("<<-?\\s*['\"]?([A-Za-z_][A-Za-z0-9_]*)['\"]?");

    /**
     * Absolute path literal in code: not preceded by a letter or digit of any script, '_', ':' (URL), '/', '.', '~'
     * or '-', and at least one name after the slash, so a bare "/" or "//" operator does not count.
     */
    private static final Pattern PATH_LITERAL =
            Pattern.compile("(?<![\\p{L}\\p{N}_:/.~\\-])(/[A-Za-z0-9_.\\-]+(?:/[A-Za-z0-9_.\\-]*)*)");

    /**
     * Top-level directories a single-segment literal must name to count as a path; "/Wh" or "/kg" in a unit
     * string is not one.
     */
    private static final Set<String> ROOT_DIRS = Set.of("app", "bin", "boot", "data", "dev", "etc", "home", "lib",
            "lib64", "media", "mnt", "opt", "proc", "root", "run", "sbin", "srv", "sys", "tmp", "usr", "var");

    /** Commands for which the core routes a Windows command line to Git Bash. */
    private static final Set<String> POSIX_COMMANDS = Set.of(
            "ls", "grep", "egrep", "fgrep", "cat", "head", "tail", "find", "rm",
            "cp", "mv", "touch", "chmod", "chown", "sed", "awk", "gawk", "cut",
            "sort", "uniq", "wc", "du", "df", "pwd", "which", "mkdir");

    private ShellCommandPaths() {
    }

    /**
     * Like {@link #firstOutsidePath(String, Path)}, but also looks inside code. Heredoc bodies are taken out of the
     * command line (code is not shell words: a division "/" or "//" there is not the root directory) and, together
     * with quoted segments such as {@code python3 -c "..."}, scanned for absolute path literals. Paths built at
     * runtime, or written into a script file that is run afterwards, are beyond any lexical check.
     *
     * @param command command text
     * @param workspace effective workspace (absolute, normalized)
     * @return the raw outside word or path literal; empty when everything stays inside
     */
    public static Optional<String> firstOutsidePathIncludingCode(final String command, final Path workspace) {
        StringBuilder line = new StringBuilder();
        StringBuilder code = new StringBuilder();
        String delimiter = null;
        for (String row : (command == null ? "" : command).split("\n", -1)) {
            if (delimiter != null) {
                (row.strip().equals(delimiter) ? line : code).append(row).append('\n');
                delimiter = row.strip().equals(delimiter) ? null : delimiter;
                continue;
            }
            line.append(row).append('\n');
            Matcher marker = HEREDOC_MARKER.matcher(row);
            delimiter = marker.find() ? marker.group(1) : null;
        }
        for (String segment : quotedSegments(line)) {
            code.append(segment).append('\n');
        }
        Optional<String> word = firstOutsidePath(line.toString(), workspace);
        if (word.isPresent()) {
            return word;
        }
        Matcher literal = PATH_LITERAL.matcher(code);
        while (literal.find()) {
            String text = literal.group(1);
            if (text.indexOf('/', 1) < 0 && !ROOT_DIRS.contains(text.substring(1))) {
                continue;
            }
            try {
                Path resolved = Path.of(literal.group(1)).normalize();
                if (!resolved.startsWith(workspace) || !WorkspacePaths.isRealPathInside(workspace, resolved)) {
                    return Optional.of(literal.group(1));
                }
            } catch (InvalidPathException ex) {
                continue;
            }
        }
        return Optional.empty();
    }

    /**
     * Bodies of the single- and double-quoted segments of a command line, left to right (backslash escapes inside
     * double quotes; an opening quote without a closing one is skipped). A linear scan on purpose: a quoted-string
     * regex recurses once per character and overflows the stack on long quoted code such as {@code python3 -c "..."}.
     *
     * @param text command line
     * @return quoted bodies, raw (escapes kept)
     */
    public static List<String> quotedSegments(final CharSequence text) {
        List<String> segments = new ArrayList<>();
        int index = 0;
        while (index < text.length()) {
            char quote = text.charAt(index);
            int end = quote == '\'' || quote == '"' ? closingQuote(text, index) : -1;
            if (end < 0) {
                index++;
                continue;
            }
            segments.add(text.subSequence(index + 1, end).toString());
            index = end + 1;
        }
        return segments;
    }

    private static int closingQuote(final CharSequence text, final int open) {
        char quote = text.charAt(open);
        int index = open + 1;
        while (index < text.length()) {
            char c = text.charAt(index);
            if (c == quote) {
                return index;
            }
            index += quote == '"' && c == '\\' ? 2 : 1;
        }
        return -1;
    }

    /**
     * First word of the command that points outside the workspace, judged for the current host OS.
     *
     * @param command command text
     * @param workspace effective workspace (absolute, normalized)
     * @return the raw outside word; empty when every path word stays inside
     */
    public static Optional<String> firstOutsidePath(final String command, final Path workspace) {
        return firstOutsidePath(command, workspace, IS_WINDOWS);
    }

    /**
     * First word of the command that points outside the workspace.
     *
     * @param command command text
     * @param workspace effective workspace (absolute, normalized)
     * @param isWindowsHost whether the command runs on a Windows host
     * @return the raw outside word; empty when every path word stays inside
     */
    public static Optional<String> firstOutsidePath(final String command, final Path workspace,
            final boolean isWindowsHost) {
        boolean isCmdSwitchStyle = isWindowsHost && !runsInPosixShell(command);
        for (String raw : tokenize(command)) {
            String token = OPERATOR_EDGES.matcher(raw).replaceAll("");
            if (token.startsWith("-")) {
                int eq = token.indexOf('=');
                token = eq > 0 ? token.substring(eq + 1) : "";
            }
            if (!looksLikePath(token) || isCmdSwitchStyle && isWindowsSwitch(token)) {
                continue;
            }
            if ("~".equals(token) || token.startsWith("~/") || token.startsWith("~\\")) {
                return Optional.of(token);
            }
            try {
                Path resolved = workspace.resolve(token).normalize();
                if (!resolved.startsWith(workspace) || !WorkspacePaths.isRealPathInside(workspace, resolved)) {
                    return Optional.of(token);
                }
            } catch (InvalidPathException ex) {
                // not a valid path (regex, code fragment): not a path word
                continue;
            }
        }
        return Optional.empty();
    }

    /**
     * Whether any segment of the command starts with a POSIX command (same table as the core).
     *
     * @param command command text
     * @return true when a segment's first word is a POSIX command
     */
    public static boolean runsInPosixShell(final String command) {
        for (String segment : SEGMENT_SPLIT.split(command == null ? "" : command)) {
            List<String> words = tokenize(segment);
            if (words.isEmpty()) {
                continue;
            }
            String first = words.get(0).replace('\\', '/');
            String base = first.substring(first.lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
            if (POSIX_COMMANDS.contains(base)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the word has the shape of a cmd.exe switch (/b, /s, /a:h).
     *
     * @param token word without quotes
     * @return true for switch-shaped words
     */
    public static boolean isWindowsSwitch(final String token) {
        return token != null && WINDOWS_SWITCH.matcher(token).matches();
    }

    /**
     * Splits on whitespace; whitespace inside paired quotes does not split and the quotes are removed.
     *
     * @param command command text
     * @return words
     */
    public static List<String> tokenize(final String command) {
        List<String> tokens = new ArrayList<>();
        if (command == null) {
            return tokens;
        }
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (quote != 0) {
                if (ch == quote) {
                    quote = 0;
                } else {
                    current.append(ch);
                }
            } else if (ch == '"' || ch == '\'') {
                quote = ch;
            } else if (Character.isWhitespace(ch)) {
                if (current.length() > 0) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(ch);
            }
        }
        if (current.length() > 0) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    private static boolean looksLikePath(final String token) {
        if (token.isBlank() || token.contains("://")) {
            return false;
        }
        return token.indexOf('/') >= 0 || token.indexOf('\\') >= 0 || "..".equals(token) || token.startsWith("~")
                || DRIVE_PREFIX.matcher(token).matches();
    }
}
