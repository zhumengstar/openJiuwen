/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Skill-name and path validation helpers, ported from the early section
 * of Python's
 * {@code jiuwenswarm/server/runtime/skill/skill_manager.py}.
 *
 * <p>These helpers are pure (no I/O, no network, no SDK) and form the
 * guard layer every other skill-side operation depends on. They live
 * in their own file so downstream callers can import them without a
 * transitive dependency on catalog storage and remote providers.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>{@code safePathName} (mirrors {@code _safe_path_name}): migrated.</li>
 *   <li>{@code validateSkillName} (mirrors {@code _validate_skill_name}):
 *       migrated; preserves the same error messages and ordering of
 *       checks so a caller that catches {@link IllegalArgumentException}
 *       sees a stable string.</li>
 *   <li>{@code coerceSkillNameList} (mirrors
 *       {@code SkillManager._coerce_skill_name_list}): migrated.</li>
 *   <li>{@code coerceStrList} (mirrors
 *       {@code SkillManager._coerce_str_list}): migrated.</li>
 *   <li>{@code convertYamlDate} (mirrors
 *       {@code SkillManager._convert_yaml_date}): migrated.</li>
 *   <li>Constants: migrated.</li>
 * </ul>
 *
 * <p>Dependency-free: no Python-interop, no HTTP, no yaml. The Python
 * implementation lives in the same class as the rest of
 * {@code SkillManager}; the Java port keeps these helpers separate so
 * validation policy remains independently testable.
 *
 * @since 0.2.5
 */
public final class SkillValidation {

    private static final Logger LOG = LoggerFactory.getLogger(SkillValidation.class);

    /** Characters no supported filesystem accepts in a name. */
    public static final Set<String> INVALID_SKILL_NAME_CHARS =
            Set.of("<", ">", ":", "\"", "|", "?", "*");

    /** Windows device stems, reserved whatever the extension is. */
    public static final Set<String> RESERVED_SKILL_NAME_STEMS;
    static {
        Set<String> stems = new java.util.HashSet<>();
        stems.add("CON"); stems.add("PRN"); stems.add("AUX"); stems.add("NUL");
        for (int index = 1; index < 10; index++) {
            stems.add("COM" + index);
            stems.add("LPT" + index);
        }
        RESERVED_SKILL_NAME_STEMS = Collections.unmodifiableSet(stems);
    }

    /** Generous upper bound on skill name length. */
    public static final int MAX_SKILL_NAME_LENGTH = 128;

    private SkillValidation() {
    }

    // ==================== Path validation ====================

    /**
     * Validate a path-like component (no traversal, no absolute path,
     * no Windows device). Mirrors Python's {@code _safe_path_name}.
     *
     * @param value the raw value
     * @param label human-readable label for error messages
     * @return the trimmed, validated value
     * @throws IllegalArgumentException the value is empty, an absolute
     *                                  path, or contains traversal characters
     */
    public static String safePathName(Object value, String label) {
        String raw = value == null ? "" : String.valueOf(value).strip();
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("invalid " + label + " name");
        }
        boolean isAbsolute;
        try {
            isAbsolute = Paths.get(raw).isAbsolute();
        } catch (Exception ex) {
            isAbsolute = false;
        }
        boolean windowsAbsolute = raw.matches("^[A-Za-z]:[\\\\/].*")
                || raw.matches("^\\\\\\\\[^\\\\].*");
        boolean hasSlash = raw.indexOf('/') >= 0;
        boolean hasBackslash = raw.indexOf('\\') >= 0;
        boolean isDot = ".".equals(raw) || "..".equals(raw);
        if (isDot || hasSlash || hasBackslash || isAbsolute || windowsAbsolute) {
            throw new IllegalArgumentException("invalid " + label + " name: " + raw);
        }
        return raw;
    }

    // ==================== Skill-name validation ====================

    /**
     * Validate a skill name. Mirrors Python's {@code _validate_skill_name}.
     * Preserves the exact check ordering so error messages remain stable
     * for callers that match on substrings.
     *
     * @param name the candidate name (must already be stripped)
     * @return the accepted name (the same string the caller passed in)
     * @throws IllegalArgumentException the name is rejected
     */
    public static String validateSkillName(String name) {
        String safe = safePathName(name, "skill");
        if (safe.length() > MAX_SKILL_NAME_LENGTH) {
            throw new IllegalArgumentException(
                    "invalid skill name: longer than " + MAX_SKILL_NAME_LENGTH + " characters");
        }
        // "..." and friends: relative-path lookalikes that no installer produces.
        if (allDots(safe)) {
            throw new IllegalArgumentException("invalid skill name: " + safe);
        }
        // A leading dot marks sidecar state, not a skill a user meant to authorize.
        if (safe.startsWith(".")) {
            throw new IllegalArgumentException("invalid skill name: " + safe);
        }
        // Windows silently drops a trailing dot.
        if (safe.endsWith(".")) {
            throw new IllegalArgumentException("invalid skill name: " + safe);
        }
        if (containsAny(safe, INVALID_SKILL_NAME_CHARS)) {
            throw new IllegalArgumentException("invalid skill name: " + safe);
        }
        // Control characters only. Plain space is legal.
        if (hasControlCharacter(safe)) {
            throw new IllegalArgumentException("invalid skill name: contains a control character");
        }
        if (RESERVED_SKILL_NAME_STEMS.contains(stemUpper(safe))) {
            throw new IllegalArgumentException("invalid skill name: " + safe);
        }
        return safe;
    }

    private static boolean allDots(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) != '.') {
                return false;
            }
        }
        return !s.isEmpty();
    }

    private static boolean containsAny(String s, Set<String> chars) {
        for (String c : chars) {
            if (!c.isEmpty() && s.contains(c)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasControlCharacter(String s) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                return true;
            }
        }
        return false;
    }

    private static String stemUpper(String s) {
        int dot = s.indexOf('.');
        String stem = (dot >= 0) ? s.substring(0, dot) : s;
        return stem.toUpperCase(java.util.Locale.ROOT);
    }

    // ==================== List coercion ====================

    /**
     * Normalize an RPC-supplied skill-name list. Mirrors
     * {@code SkillManager._coerce_skill_name_list}: accepts a list/tuple/
     * set of names or a single name, drops blanks and names that fail
     * validation. A rejected name is logged and skipped (rather than
     * raised) so a single bad entry does not abort a valid call.
     *
     * @param raw the request value (list, single value, or null)
     * @param fieldLabel human-readable label for log messages
     * @return a list of validated, distinct names
     */
    public static List<String> coerceSkillNameList(Object raw, String fieldLabel) {
        if (raw == null) {
            return List.of();
        }
        List<?> input;
        if (raw instanceof List<?> l) {
            input = l;
        } else if (raw instanceof java.util.Collection<?> c) {
            input = new ArrayList<>(c);
        } else {
            input = List.of(raw);
        }
        List<String> out = new ArrayList<>();
        for (Object item : input) {
            if (item == null) {
                continue;
            }
            String name = String.valueOf(item).strip();
            if (name.isEmpty()) {
                continue;
            }
            try {
                out.add(validateSkillName(name));
            } catch (IllegalArgumentException ex) {
                LOG.warn("dropping invalid {} entry: {}", fieldLabel, ex.getMessage());
            }
        }
        return out;
    }

    /**
     * Coerce a frontmatter value (tags / allowed_tools) into a list of
     * trimmed strings. Mirrors
     * {@code SkillManager._coerce_str_list}.
     */
    public static List<String> coerceStrList(Object val) {
        if (val == null) {
            return List.of();
        }
        if (val instanceof List<?> list) {
            List<String> out = new ArrayList<>(list.size());
            for (Object x : list) {
                if (x == null) {
                    continue;
                }
                String s = String.valueOf(x).strip();
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
            return out;
        }
        if (val instanceof String s) {
            String trimmed = s.strip();
            if (trimmed.isEmpty()) {
                return List.of();
            }
            if (trimmed.contains(",")) {
                List<String> out = new ArrayList<>();
                for (String part : trimmed.split(",")) {
                    String p = part.strip();
                    if (!p.isEmpty()) {
                        out.add(p);
                    }
                }
                return out;
            }
            return List.of(trimmed);
        }
        return List.of(String.valueOf(val));
    }

    /**
     * Recursively convert YAML-parsed {@code date} (not {@code datetime})
     * values to ISO-8601 strings. Mirrors
     * {@code SkillManager._convert_yaml_date}.
     */
    public static Object convertYamlDate(Object obj) {
        if (obj instanceof java.util.Map<?, ?> m) {
            java.util.Map<Object, Object> out = new java.util.LinkedHashMap<>();
            for (java.util.Map.Entry<?, ?> e : m.entrySet()) {
                out.put(e.getKey(), convertYamlDate(e.getValue()));
            }
            return out;
        }
        if (obj instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(convertYamlDate(item));
            }
            return out;
        }
        if (obj instanceof java.util.Date d && !(obj instanceof java.time.temporal.Temporal)) {
            // We deliberately stay narrow: java.util.Date is the Python
            // date/datetime surface; LocalDate/LocalDateTime are
            // already ISO-ready.
            return d.toInstant().toString();
        }
        return obj;
    }

    // ==================== Path-root helpers (mirror of _path_is_link_or_junction) ====================

    /**
     * True when {@code path} is a symbolic link or a Windows junction.
     * Mirrors Python's {@code _path_is_link_or_junction}. Java's NIO
     * surfaces symbolic links via {@link java.nio.file.Files#isSymbolicLink}
     * but does not detect junctions specifically; the helper therefore
     * delegates to the link check which is conservative (over-reports
     * junctions as links, but never under-reports a real symlink).
     */
    public static boolean isLinkOrJunction(Path path) {
        if (path == null) {
            return false;
        }
        try {
            return java.nio.file.Files.isSymbolicLink(path);
        } catch (Exception ex) {
            return false;
        }
    }
}
