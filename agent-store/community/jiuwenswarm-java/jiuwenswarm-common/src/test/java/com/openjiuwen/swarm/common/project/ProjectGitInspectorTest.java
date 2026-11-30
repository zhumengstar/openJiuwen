/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.project;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProjectGitInspectorTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void reportsNonRepositoryAndRejectsWorkMode() {
        ProjectGitInspector inspector = new ProjectGitInspector();
        ProjectMetadata code = project("code");
        assertThat(inspector.inspect(code)).satisfies(status -> {
            assertThat(status.git()).isFalse();
            assertThat(status.toPayload(code)).containsKeys("repo", "working_tree", "branches");
        });
        assertThatThrownBy(() -> inspector.inspect(project("work")))
                .isInstanceOf(ProjectGitException.class)
                .extracting(error -> ((ProjectGitException) error).code()).isEqualTo("WORK_MODE_MISMATCH");
    }

    @Test
    void readsBranchHeadAndWorkingTreeCounts() throws Exception {
        Assumptions.assumeTrue(command("git", "--version") == 0, "Git is required for this compatibility test");
        assertThat(command("git", "-C", temporaryDirectory.toString(), "init", "-b", "main")).isZero();
        Files.writeString(temporaryDirectory.resolve("tracked.txt"), "first\n");
        assertThat(command("git", "-C", temporaryDirectory.toString(), "add", "tracked.txt")).isZero();
        assertThat(command("git", "-C", temporaryDirectory.toString(), "-c", "user.name=Test",
                "-c", "user.email=test@example.invalid", "commit", "-m", "initial")).isZero();
        Files.writeString(temporaryDirectory.resolve("tracked.txt"), "changed\n");
        Files.writeString(temporaryDirectory.resolve("new.txt"), "new\n");

        ProjectMetadata project = project("code");
        ProjectGitStatus status = new ProjectGitInspector().inspect(project);
        assertThat(status.git()).isTrue();
        assertThat(status.branch()).isEqualTo("main");
        assertThat(status.head()).isNotBlank();
        assertThat(status.dirty()).isTrue();
        assertThat(status.unstaged()).isEqualTo(1);
        assertThat(status.untracked()).isEqualTo(1);
        assertThat(status.localBranches()).containsExactly("main");
    }

    private ProjectMetadata project(String workMode) {
        return new ProjectMetadata("proj_12345678", "test", temporaryDirectory.toString(),
                false, 0, false, 1.0D, 1.0D, workMode, Map.of());
    }

    private static int command(String... command) throws Exception {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
        return process.waitFor();
    }
}
