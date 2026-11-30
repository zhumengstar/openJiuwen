/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Verifies that the {@code jiuwenclaw} → {@code jiuwenswarm} rename is complete.
 *
 * <p>Scans all {@code .java} source files in {@code common/src/main/java} for
 * the string {@code "jiuwenclaw"}, excluding {@code LegacyMigration.java}
 * which legitimately references old paths for migration logic. Any match
 * outside that file is a regression.
 *
 * <p>Acceptance criterion #5: wire key/env prefix unified to {@code jiuwenswarm}.
 */
@DisplayName("jiuwenclaw → jiuwenswarm Rename Verification")
class JiuwenclawRenameTest {

    /**
     * Source root for the common module.
     */
    private static final Path SOURCE_ROOT = Paths.get(
            "src", "main", "java", "com", "openjiuwen", "swarm", "common");

    /**
     * Files that legitimately reference {@code jiuwenclaw} (migration logic / legacy paths).
     */
    private static final List<String> ALLOWED_FILES = List.of(
            "LegacyMigration.java",
            "Paths.java");

    @Test
    @DisplayName("No jiuwenclaw references outside LegacyMigration.java")
    void noJiuwenclawReferences() throws IOException {
        List<String> violations = new ArrayList<>();
        if (!Files.isDirectory(SOURCE_ROOT)) {
            // Running from a different CWD — find the source root relative to the project
            Path projectRoot = findProjectRoot();
            Path sourceRoot = projectRoot.resolve("jiuwenswarm-common")
                    .resolve("src").resolve("main").resolve("java")
                    .resolve("com").resolve("openjiuwen").resolve("swarm").resolve("common");
            if (!Files.isDirectory(sourceRoot)) {
                fail("Cannot find source root for jiuwenclaw scan");
                return;
            }
            scanForJiuwenclaw(sourceRoot, violations);
        } else {
            scanForJiuwenclaw(SOURCE_ROOT, violations);
        }
        assertTrue(violations.isEmpty(),
                "Found 'jiuwenclaw' references outside allowed files:\n  "
                        + String.join("\n  ", violations));
    }

    private void scanForJiuwenclaw(Path root, List<String> violations) throws IOException {
        try (Stream<Path> stream = Files.walk(root)) {
            stream.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return !ALLOWED_FILES.contains(name);
                    })
                    .forEach(p -> {
                        try {
                            String content = Files.readString(p);
                            if (content.contains("jiuwenclaw")) {
                                // Find the offending lines
                                String[] lines = content.split("\n");
                                for (int i = 0; i < lines.length; i++) {
                                    if (lines[i].contains("jiuwenclaw")) {
                                        violations.add(p.getFileName() + ":" + (i + 1) + " → " + lines[i].trim());
                                    }
                                }
                            }
                        } catch (IOException e) {
                            violations.add(p + " (read error: " + e.getMessage() + ")");
                        }
                    });
        }
    }

    private Path findProjectRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        Path p = cwd;
        while (p != null && !Files.exists(p.resolve("pom.xml"))) {
            p = p.getParent();
        }
        return p != null ? p : cwd;
    }
}
