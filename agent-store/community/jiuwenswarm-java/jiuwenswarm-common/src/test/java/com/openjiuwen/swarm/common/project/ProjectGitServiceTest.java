/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.project;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

class ProjectGitServiceTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void initializesBranchesCommitsAndRejectsUnsafeRefs() throws Exception {
        Path projectRoot = Files.createDirectories(temporaryDirectory.resolve("project"));
        ProjectMetadata project = project(projectRoot);
        ProjectGitService service = new ProjectGitService();

        ProjectGitStatus initialized = service.initialize(project, "main");
        git(projectRoot, "config", "user.name", "JiuwenSwarm Test");
        git(projectRoot, "config", "user.email", "test@example.invalid");
        Files.writeString(projectRoot.resolve("README.md"), "initial\n");
        Map<String, Object> commit = service.commit(project, "initial", true, List.of(), false, true);
        Map<String, Object> branch = service.createBranch(project, "feature/code", null, true);

        assertThat(initialized.git()).isTrue();
        assertThat(commit).containsEntry("committed", true);
        assertThat(String.valueOf(commit.get("commit_hash"))).matches("[0-9a-f]{40,64}");
        assertThat(branch).containsEntry("branch", "feature/code").containsEntry("checked_out", true);
        assertThat(new ProjectGitInspector().inspect(project).branch()).isEqualTo("feature/code");
        assertThatThrownBy(() -> service.createBranch(project, "../escape", null, true))
                .isInstanceOf(ProjectGitException.class)
                .extracting(error -> ((ProjectGitException) error).code()).isEqualTo("BAD_REQUEST");
    }

    @Test
    void onlyStagesProjectRelativePaths() throws Exception {
        Path projectRoot = Files.createDirectories(temporaryDirectory.resolve("project"));
        ProjectMetadata project = project(projectRoot);
        ProjectGitService service = new ProjectGitService();
        service.initialize(project, "main");
        git(projectRoot, "config", "user.name", "JiuwenSwarm Test");
        git(projectRoot, "config", "user.email", "test@example.invalid");
        Files.writeString(projectRoot.resolve("safe.txt"), "safe\n");

        assertThatThrownBy(() -> service.commit(project, "unsafe", false,
                List.of(temporaryDirectory.resolve("outside.txt").toString()), false, true))
                .isInstanceOf(ProjectGitException.class)
                .extracting(error -> ((ProjectGitException) error).code()).isEqualTo("BAD_REQUEST");
        assertThat(service.commit(project, "safe", false, List.of("safe.txt"), false, true))
                .containsEntry("committed", true);
    }

    @Test
    void switchesAndPushesToANamedLocalRemote() throws Exception {
        Path projectRoot = Files.createDirectories(temporaryDirectory.resolve("project"));
        Path remoteRoot = temporaryDirectory.resolve("remote.git");
        gitAt(temporaryDirectory, "init", "--bare", remoteRoot.toString());
        ProjectMetadata project = project(projectRoot);
        ProjectGitService service = new ProjectGitService();
        service.initialize(project, "main");
        git(projectRoot, "config", "user.name", "JiuwenSwarm Test");
        git(projectRoot, "config", "user.email", "test@example.invalid");
        git(projectRoot, "remote", "add", "origin", remoteRoot.toString());
        Files.writeString(projectRoot.resolve("README.md"), "initial\n");
        service.commit(project, "initial", true, List.of(), false, true);

        Map<String, Object> pushed = service.push(project, "origin", "main", true, false, false);
        service.createBranch(project, "feature/code", null, true);
        Map<String, Object> switched = service.switchBranch(project, "main", true);

        assertThat(pushed).containsEntry("pushed", true).containsEntry("upstream_set", true);
        assertThat(switched).containsEntry("switched", true).containsEntry("current_branch", "main");
        assertThat(gitOutput(remoteRoot, "rev-parse", "refs/heads/main")).matches("[0-9a-f]{40,64}");
    }

    private ProjectMetadata project(Path root) {
        return new ProjectMetadata("proj_1234abcd", "Code", root.toString(), false, 0,
                false, 0.0D, 0.0D, "code", Map.of());
    }

    private static void git(Path root, String... args) throws Exception {
        gitAt(root, args);
    }

    private static String gitOutput(Path root, String... args) throws Exception {
        String[] command = new String[args.length + 3];
        command[0] = "git";
        command[1] = "-C";
        command[2] = root.toString();
        System.arraycopy(args, 0, command, 3, args.length);
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        assertThat(process.waitFor()).as(output).isZero();
        return output.strip();
    }

    private static void gitAt(Path root, String... args) throws Exception {
        gitOutput(root, args);
    }
}
