/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.debug_trace;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Slash directive parsing — shared between Agent/Code and Team modes.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/debug_trace/directives.py}.
 * Provides:
 * <ul>
 *   <li>{@link #DEBUG_PREFIX} — the {@code /debug} directive.</li>
 *   <li>{@link #stripSlashDirective(String, String)} — generic primitive
 *       (strip a leading {@code /<prefix> } directive, requiring
 *       whitespace after the prefix).</li>
 *   <li>{@link #stripDebugDirective(String)} — Agent/Code wrapper that
 *       also tolerates a leading {@code <system-reminder>...</system-reminder>}
 *       block and rejects a bare {@code /debug} so an empty query never
 *       reaches the model.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class DebugTraceDirectives {

    /** Mirrors Python's {@code DEBUG_PREFIX = "/debug"}. */
    public static final String DEBUG_PREFIX = "/debug";

    /**
     * Leading {@code <system-reminder>...</system-reminder>} block
     * tolerator. Mirrors Python's
     * {@code _LEADING_SYSTEM_REMINDER_RE}.
     */
    private static final Pattern LEADING_SYSTEM_REMINDER_RE = Pattern.compile(
            "^(\\s*<system-reminder>.*?</system-reminder>)(.*)",
            Pattern.DOTALL);

    private DebugTraceDirectives() {
    }

    /**
     * Strip a leading {@code <prefix> } directive from {@code query}.
     * Returns a 2-element array {@code [cleaned, wasPresent]} (a Java
     * stand-in for Python's {@code tuple[str, bool]}).
     *
     * <p>Requires whitespace after the prefix ({@code /debugfoo x} is
     * NOT recognised for prefix {@code /debug}). A bare prefix with no
     * following text IS recognised and yields {@code ["", true]};
     * callers that must reject a bare directive do so themselves.
     *
     * <p>Non-String inputs are returned unchanged with
     * {@code wasPresent=false}.
     */
    public static Object[] stripSlashDirective(String query, String prefix) {
        if (query == null || prefix == null) {
            return new Object[] {query, false};
        }
        String stripped = stripLeft(query);
        if (!stripped.startsWith(prefix)) {
            return new Object[] {query, false};
        }
        String remainder = stripped.substring(prefix.length());
        if (!remainder.isEmpty() && !Character.isWhitespace(remainder.charAt(0))) {
            return new Object[] {query, false};
        }
        return new Object[] {stripLeft(remainder), true};
    }

    /**
     * Convenience overload returning a typed result.
     */
    public static DirectiveResult stripSlash(String query, String prefix) {
        Object[] arr = stripSlashDirective(query, prefix);
        return new DirectiveResult((String) arr[0], (Boolean) arr[1]);
    }

    /**
     * Strip a leading {@code /debug } directive from {@code query}
     * (Agent/Code path). Mirrors Python's {@code strip_debug_directive}.
     *
     * <p>Unlike the bare {@link #stripSlashDirective(String, String)},
     * this:
     * <ul>
     *   <li>Tolerates a leading {@code <system-reminder>...</system-reminder>}
     *       block (injected by Plan mode) — the reminder is preserved
     *       and {@code /debug} is looked for in the user text after it.</li>
     *   <li>Rejects a bare {@code /debug} with no prompt, so an empty
     *       query is never sent to the model.</li>
     * </ul>
     */
    public static DirectiveResult stripDebugDirective(String query) {
        if (!(query instanceof String)) {
            return new DirectiveResult(query, false);
        }
        SplitResult split = splitLeadingSystemReminder(query);
        DirectiveResult inner = stripSlash(split.body(), DEBUG_PREFIX);
        if (!inner.wasPresent()) {
            return new DirectiveResult(query, false);
        }
        if (inner.cleaned().strip().isEmpty()) {
            return new DirectiveResult(query, false);
        }
        return new DirectiveResult(split.prefix() + inner.cleaned(), true);
    }

    private static SplitResult splitLeadingSystemReminder(String query) {
        if (query == null) {
            return new SplitResult("", "");
        }
        Matcher m = LEADING_SYSTEM_REMINDER_RE.matcher(query);
        if (m.matches()) {
            return new SplitResult(m.group(1), m.group(2));
        }
        return new SplitResult("", query);
    }

    private static String stripLeft(String s) {
        int i = 0;
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
            i++;
        }
        return s.substring(i);
    }

    /** Typed result for {@link #stripSlash(String, String)} and
     *  {@link #stripDebugDirective(String)}. Mirrors Python's
     *  {@code tuple[str, bool]}. */
    public record DirectiveResult(String cleaned, boolean wasPresent) {
    }

    private record SplitResult(String prefix, String body) {
    }
}
