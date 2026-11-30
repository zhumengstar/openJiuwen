/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev.stages;

import java.util.Set;

/**
 * PACKAGE stage constants.
 *
 * <p>Mirrors the package exclusion sets in Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/stages/package_stage.py}.
 * The class exposes them as static finals so the actual
 * {@code PackageStageHandler} body (which depends on the agent-core
 * SDK + the SkillDevState mutation) can reuse them when it lands.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>All 4 sets: migrated.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class PackageStageConstants {

    private PackageStageConstants() {
    }

    /**
     * Directory names that are excluded from the package archive at
     * every level. Mirrors Python's {@code _EXCLUDE_DIRS}.
     */
    public static final Set<String> EXCLUDE_DIRS = Set.of("__pycache__", "node_modules", ".git");

    /**
     * File names that are excluded at every level. Mirrors Python's
     * {@code _EXCLUDE_FILES}.
     */
    public static final Set<String> EXCLUDE_FILES = Set.of(".DS_Store");

    /** Glob patterns excluded at every level. Mirrors {@code _EXCLUDE_GLOBS}. */
    public static final Set<String> EXCLUDE_GLOBS = Set.of("*.pyc");

    /**
     * Directory names that are excluded only at the package root.
     * Mirrors Python's {@code _ROOT_EXCLUDE_DIRS}.
     */
    public static final Set<String> ROOT_EXCLUDE_DIRS = Set.of("evals");

    /**
     * Test whether a directory name matches one of the
     * {@link #EXCLUDE_DIRS} entries. Mirrors Python's
     * {@code _should_exclude} (the 'any part in EXCLUDE_DIRS' branch).
     */
    public static boolean shouldExcludeDir(String dirName) {
        return dirName != null && EXCLUDE_DIRS.contains(dirName);
    }

    /**
     * Test whether a file name matches one of the
     * {@link #EXCLUDE_FILES} entries.
     */
    public static boolean shouldExcludeFile(String fileName) {
        return fileName != null && EXCLUDE_FILES.contains(fileName);
    }

    /**
     * Test whether a relative path's first segment matches one of
     * the {@link #ROOT_EXCLUDE_DIRS} entries. Mirrors Python's
     * {@code _should_exclude} (the 'len(parts) > 0 and parts[0] in
     * ROOT_EXCLUDE_DIRS' branch).
     */
    public static boolean shouldExcludeRootDir(String relativePath) {
        if (relativePath == null || relativePath.isEmpty()) {
            return false;
        }
        int slash = relativePath.indexOf('/');
        String first = slash < 0 ? relativePath : relativePath.substring(0, slash);
        return ROOT_EXCLUDE_DIRS.contains(first);
    }

    /**
     * Test whether a file name matches any of the
     * {@link #EXCLUDE_GLOBS} glob patterns. Uses a minimal
     * fnmatch-style translation (only {@code *} is supported, which
     * matches every other char) — matches Python's
     * {@code fnmatch.fnmatch} behaviour for the simple patterns
     * the package exclusions use.
     */
    public static boolean shouldExcludeGlob(String fileName) {
        if (fileName == null) {
            return false;
        }
        for (String pat : EXCLUDE_GLOBS) {
            if (matchGlob(pat, fileName)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchGlob(String pattern, String text) {
        // Translate fnmatch-style pattern (only '*' wildcard) to a
        // state-machine check. No escaping or character classes.
        int pi = 0;
        int ti = 0;
        int star = -1;
        int match = 0;
        while (ti < text.length()) {
            if (pi < pattern.length() && pattern.charAt(pi) == '*') {
                star = pi++;
                match = ti;
            } else if (pi < pattern.length() && pattern.charAt(pi) == text.charAt(ti)) {
                pi++;
                ti++;
            } else if (star != -1) {
                pi = star + 1;
                match++;
                ti = match;
            } else {
                return false;
            }
        }
        while (pi < pattern.length() && pattern.charAt(pi) == '*') {
            pi++;
        }
        return pi == pattern.length();
    }
}
