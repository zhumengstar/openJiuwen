/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.workspace;

import java.util.Collection;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds the first command a shell script runs, for a first-word command allowlist (the first whitespace-separated
 * word may be a shebang, a comment or an assignment such as {@code LOG=$(python3 -c ...)}). Skipped:
 * <ul>
 * <li>blank lines and comments (the shebang included);</li>
 * <li>assignment words ({@code NAME=value}, {@code NAME+=value});</li>
 * <li>reserved words that open or close a compound command ({@code if then elif else fi while until do done esac !
 * { }}, parentheses), {@code [[ ... ]]} tests, and the heads of {@code for}, {@code case}, {@code select},
 * {@code function} and {@code name()} definitions;</li>
 * <li>redirections written before the command ({@code >out cmd}, {@code 2> err cmd}).</li>
 * </ul>
 *
 * <p>A command substitution ({@code $( )} or backquotes) in any of these words, or as the command word itself
 * ({@code $(which python3) x}), runs first, so its first command counts. Built-ins such as {@code set},
 * {@code export}, {@code [}, {@code eval} or {@code time} are commands. A lexical scan, not a shell parser: a
 * {@code case} pattern before any command may be read as a command word.</p>
 *
 * @since 0.1.3
 */
public final class ShellLeadingCommand {
    /** Reserved words that may stand where a command starts and are not commands themselves. */
    private static final Set<String> RESERVED = Set.of("if", "then", "elif", "else", "fi", "while", "until", "do",
            "done", "esac", "!", "{", "}");

    /** Reserved words whose remaining words, up to the next separator, are not commands. */
    private static final Set<String> HEADS = Set.of("for", "case", "select", "function");

    private static final Pattern ASSIGNMENT = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*(\\[[^\\]]*\\])?\\+?=.*",
            Pattern.DOTALL);

    /** A redirection operator with its target in the same word ({@code >out}, {@code 2>&1}). */
    private static final Pattern REDIRECTION = Pattern.compile("^[0-9]*(?:&>|>&|<&|>>|<<<|<<|<>|>|<)\\S+$");

    /** A bare redirection operator; its target is the next word. */
    private static final Pattern BARE_REDIRECTION = Pattern.compile("^[0-9]*(?:&>|>>|<<<|<<|<>|>|<)$");

    private ShellLeadingCommand() {
    }

    /**
     * First command word the script runs.
     *
     * @param script shell script or command line (may be null)
     * @return the command word without quotes; empty when the script runs no command
     */
    public static Optional<String> of(final String script) {
        Lexer lexer = new Lexer(script == null ? "" : script);
        boolean isSkippingHead = false;
        boolean isInTest = false;
        boolean isTargetNext = false;
        for (Optional<String> next = lexer.next(); next.isPresent(); next = lexer.next()) {
            String word = next.get();
            if (Lexer.SEPARATOR.equals(word)) {
                isSkippingHead = false;
                isTargetNext = false;
                continue;
            }
            Optional<String> substituted = firstSubstitutedCommand(word);
            if (substituted.isPresent()) {
                // 命令替换先于它所在的命令执行（赋值、重定向目标、for 头、[[ ]] 里的也一样）
                return substituted;
            }
            if (isTargetNext || isInTest || isSkippingHead) {
                isTargetNext = false;
                isInTest = isInTest && !"]]".equals(word);
                continue;
            }
            if ("[[".equals(word)) {
                isInTest = true;
            } else if (HEADS.contains(word) || lexer.consumeEmptyParens()) {
                isSkippingHead = true;
            } else {
                // 单独的重定向符号：目标是下一个词；保留字、赋值词与带目标的重定向都不是命令
                isTargetNext = BARE_REDIRECTION.matcher(word).matches();
                if (!isTargetNext && !RESERVED.contains(word) && !ASSIGNMENT.matcher(word).matches()
                        && !REDIRECTION.matcher(word).matches()) {
                    return Optional.of(commandName(word));
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Whether a command word is on the allowlist, matched the way the core shell operation matches the first word:
     * the word itself, or a path ending in {@code /name} or {@code \name}.
     *
     * @param command command word
     * @param allowlist allowed command names
     * @return true when allowed
     */
    public static boolean isAllowed(final String command, final Collection<String> allowlist) {
        if (command == null || allowlist == null) {
            return false;
        }
        return allowlist.stream().anyMatch(allowed -> command.equals(allowed)
                || command.endsWith("/" + allowed)
                || command.endsWith("\\" + allowed));
    }

    /**
     * Interpreter named by the script's shebang line ({@code #!/bin/bash} gives {@code bash},
     * {@code #!/usr/bin/env python3} gives {@code python3}).
     *
     * @param script script text (may be null)
     * @return interpreter base name, lower case; empty without a shebang
     */
    public static Optional<String> shebangInterpreter(final String script) {
        String text = script == null ? "" : script.stripLeading();
        if (!text.startsWith("#!")) {
            return Optional.empty();
        }
        int end = text.indexOf('\n');
        String[] words = (end < 0 ? text.substring(2) : text.substring(2, end)).trim().split("\\s+");
        int index = 0;
        if (words.length > 1 && "env".equals(baseName(words[0]))) {
            index = 1;
            while (index < words.length - 1 && words[index].startsWith("-")) {
                index++;
            }
        }
        String interpreter = baseName(words[index]);
        return interpreter.isEmpty() ? Optional.empty() : Optional.of(interpreter.toLowerCase(Locale.ROOT));
    }

    /**
     * The script without its comment lines (lines whose first non-blank character is {@code #}, the shebang
     * included), for lexical checks that would otherwise read paths or commands mentioned in comments.
     *
     * @param script script text (may be null)
     * @return the remaining lines
     */
    public static String withoutCommentLines(final String script) {
        StringBuilder kept = new StringBuilder();
        for (String line : (script == null ? "" : script).split("\n", -1)) {
            if (!line.stripLeading().startsWith("#")) {
                kept.append(line).append('\n');
            }
        }
        return kept.toString();
    }

    private static String baseName(final String path) {
        String normalized = path.replace('\\', '/');
        return normalized.substring(normalized.lastIndexOf('/') + 1);
    }

    // 词里第一个命令替换（$( ) 或反引号；单引号里的不算，$(( )) 是算术不算）里的首个命令
    private static Optional<String> firstSubstitutedCommand(final String word) {
        char quote = 0;
        for (int i = 0; i < word.length(); i++) {
            char ch = word.charAt(i);
            boolean isDollarParen = ch == '$' && i + 1 < word.length() && word.charAt(i + 1) == '(';
            if (ch == '\\' && quote != '\'') {
                i++;
            } else if (quote == 0 && (ch == '\'' || ch == '"')) {
                quote = ch;
            } else if (ch == quote) {
                quote = 0;
            } else if (quote != '\'' && (isDollarParen || ch == '`')) {
                int start = isDollarParen ? i + 2 : i + 1;
                int close = isDollarParen ? Lexer.closingParen(word, start) : word.indexOf('`', start);
                boolean isArithmetic = isDollarParen && start < word.length() && word.charAt(start) == '(';
                Optional<String> inner = isArithmetic ? Optional.empty()
                        : of(word.substring(start, close < 0 ? word.length() : close));
                if (inner.isPresent()) {
                    return inner;
                }
                i = close < 0 ? word.length() : close;
            } else {
                // 普通字符既不开合引号也不开始命令替换，接着看下一个字符
                continue;
            }
        }
        return Optional.empty();
    }

    // 命令词去掉引号与转义；紧跟的重定向（python3>log）不算命令名
    private static String commandName(final String word) {
        StringBuilder plain = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < word.length(); i++) {
            char ch = word.charAt(i);
            if (quote == 0 && (ch == '\'' || ch == '"')) {
                quote = ch;
            } else if (quote != 0 && ch == quote) {
                quote = 0;
            } else if (ch == '\\' && quote != '\'' && i + 1 < word.length()) {
                plain.append(word.charAt(++i));
            } else if (quote == 0 && (ch == '<' || ch == '>')) {
                break;
            } else {
                plain.append(ch);
            }
        }
        return plain.toString();
    }

    /** Splits shell text into words and separators (newline, ; &amp; | and parentheses). */
    private static final class Lexer {
        static final String SEPARATOR = "\n";

        private static final String BREAKS = "\n;&|()";

        // 紧跟的“()”（name() 函数定义），中间与前面可有空格或制表符
        private static final Pattern EMPTY_PARENS = Pattern.compile("[ \\t]*\\([ \\t]*\\)");

        private final String text;

        private int pos;

        Lexer(final String text) {
            this.text = text;
        }

        Optional<String> next() {
            while (pos < text.length()) {
                char ch = text.charAt(pos);
                if (ch == '\\' && pos + 1 < text.length() && text.charAt(pos + 1) == '\n') {
                    pos += 2;
                } else if (ch == ' ' || ch == '\t' || ch == '\r') {
                    pos++;
                } else if (ch == '#') {
                    while (pos < text.length() && text.charAt(pos) != '\n') {
                        pos++;
                    }
                } else if (ch == '&' && pos + 1 < text.length() && text.charAt(pos + 1) == '>') {
                    return Optional.of(word());
                } else if (BREAKS.indexOf(ch) >= 0) {
                    pos++;
                    return Optional.of(SEPARATOR);
                } else {
                    return Optional.of(word());
                }
            }
            return Optional.empty();
        }

        // 紧跟的“()”：跳过并返回 true
        boolean consumeEmptyParens() {
            Matcher parens = EMPTY_PARENS.matcher(text).region(pos, text.length());
            if (!parens.lookingAt()) {
                return false;
            }
            pos = parens.end();
            return true;
        }

        private String word() {
            int start = pos;
            while (pos < text.length()) {
                char ch = text.charAt(pos);
                boolean isRedirectAmp = ch == '&' && (pos == start || "<>".indexOf(text.charAt(pos - 1)) >= 0);
                if (ch == ' ' || ch == '\t' || ch == '\r' || (BREAKS.indexOf(ch) >= 0 && !isRedirectAmp)) {
                    break;
                }
                pos = skipUnit(ch);
            }
            return text.substring(start, pos);
        }

        // 读过一个单位（引号串、$( ) / ${ } 块、反引号串、转义字符或普通字符），返回其后的位置
        private int skipUnit(final char ch) {
            if (ch == '\\') {
                return Math.min(pos + 2, text.length());
            }
            if (ch == '\'' || ch == '`') {
                int close = text.indexOf(ch, pos + 1);
                return close < 0 ? text.length() : close + 1;
            }
            if (ch == '"') {
                return closingDoubleQuote(text, pos + 1);
            }
            if (ch == '$' && pos + 1 < text.length() && (text.charAt(pos + 1) == '(' || text.charAt(pos + 1) == '{')) {
                int close = text.charAt(pos + 1) == '(' ? closingParen(text, pos + 2)
                        : text.indexOf('}', pos + 2);
                return close < 0 ? text.length() : close + 1;
            }
            return pos + 1;
        }

        static int closingDoubleQuote(final String text, final int from) {
            int index = from;
            while (index < text.length()) {
                char ch = text.charAt(index);
                if (ch == '\\') {
                    index += 2;
                } else if (ch == '"') {
                    return index + 1;
                } else if (ch == '$' && index + 1 < text.length() && text.charAt(index + 1) == '(') {
                    int close = closingParen(text, index + 2);
                    index = close < 0 ? text.length() : close + 1;
                } else {
                    index++;
                }
            }
            return text.length();
        }

        // 与 from 前的“(”配对的“)”的位置（跳过引号与嵌套括号）；没有时 -1
        static int closingParen(final String text, final int from) {
            int depth = 1;
            int index = from;
            while (index < text.length()) {
                char ch = text.charAt(index);
                if (ch == '\\') {
                    index += 2;
                    continue;
                }
                if (ch == '\'') {
                    int close = text.indexOf('\'', index + 1);
                    index = close < 0 ? text.length() : close + 1;
                    continue;
                }
                if (ch == '"') {
                    index = closingDoubleQuote(text, index + 1);
                    continue;
                }
                if (ch == ')' && depth == 1) {
                    return index;
                }
                if (ch == '(') {
                    depth++;
                }
                if (ch == ')') {
                    depth--;
                }
                index++;
            }
            return -1;
        }
    }
}
