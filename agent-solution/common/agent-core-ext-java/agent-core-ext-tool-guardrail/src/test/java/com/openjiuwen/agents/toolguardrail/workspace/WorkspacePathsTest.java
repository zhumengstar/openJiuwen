/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.workspace;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * WorkspacePaths: glob semantics, real-path guard, error sanitizing.
 */
class WorkspacePathsTest {
    @TempDir
    Path tempDir;

    @Test
    void compileGlobSingleStarStaysWithinOneDirectory() {
        Pattern pattern = WorkspacePaths.compileGlob("*.md");

        assertThat(pattern.matcher("readme.md").matches()).isTrue();
        assertThat(pattern.matcher("docs/notes.md").matches()).as("* does not cross directories").isFalse();
    }

    @Test
    void compileGlobDoubleStarPrefixMatchesZeroOrMoreDirectories() {
        Pattern pattern = WorkspacePaths.compileGlob("**/*.md");

        assertThat(pattern.matcher("readme.md").matches()).as("zero directories").isTrue();
        assertThat(pattern.matcher("docs/sub/deep.md").matches()).isTrue();
        assertThat(pattern.matcher("docs/sample.txt").matches()).isFalse();
    }

    @Test
    void compileGlobDoubleStarInMiddleIncludesDirectChildren() {
        Pattern pattern = WorkspacePaths.compileGlob("docs/**/*.txt");

        assertThat(pattern.matcher("docs/sample.txt").matches()).isTrue();
        assertThat(pattern.matcher("docs/sub/a.txt").matches()).isTrue();
        assertThat(pattern.matcher("other/a.txt").matches()).isFalse();
    }

    @Test
    void compileGlobBracesAndQuestionMarkSupported() {
        Pattern pattern = WorkspacePaths.compileGlob("out/*.{md,csv}");

        assertThat(pattern.matcher("out/report.md").matches()).isTrue();
        assertThat(pattern.matcher("out/data.csv").matches()).isTrue();
        assertThat(pattern.matcher("out/pic.png").matches()).isFalse();
        assertThat(WorkspacePaths.compileGlob("f?.txt").matcher("f1.txt").matches()).isTrue();
    }

    @Test
    void isRealPathInsideMissingTargetUnderRootTrue() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("ws"));

        assertThat(WorkspacePaths.isRealPathInside(root, root.resolve("new/dir/file.txt"))).isTrue();
    }

    @Test
    void isRealPathInsideSymlinkPointingOutsideFalse() throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("ws"));
        Path outside = Files.createDirectories(tempDir.resolve("outside"));
        Files.writeString(outside.resolve("secret.txt"), "secret");
        Path link = root.resolve("link_out");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (java.io.IOException | UnsupportedOperationException | SecurityException ex) {
            // symbolic links not permitted here (Windows without privilege)
            org.junit.jupiter.api.Assumptions.abort("symlink not permitted: " + ex.getMessage());
        }

        assertThat(WorkspacePaths.isRealPathInside(root, link.resolve("secret.txt"))).isFalse();
        assertThat(WorkspacePaths.isRealPathInside(root, link.resolve("new-file.txt")))
                .as("creating a file through the link escapes too").isFalse();
    }

    @Test
    void sanitizeStripsWorkspaceAbsolutePath() {
        Path root = tempDir.resolve("ws").toAbsolutePath();
        String message = "File not found: " + root.resolve("docs").resolve("a.txt") + " while executing read_file";

        String sanitized = WorkspacePaths.sanitize(message, root);

        assertThat(sanitized).doesNotContain(root.toString()).contains("a.txt");
    }

    @Test
    void relativeUsesForwardSlashes() {
        Path root = tempDir.resolve("ws").toAbsolutePath();

        assertThat(WorkspacePaths.relative(root, root.resolve("docs").resolve("sub").resolve("a.txt")))
                .isEqualTo("docs/sub/a.txt");
    }
}
