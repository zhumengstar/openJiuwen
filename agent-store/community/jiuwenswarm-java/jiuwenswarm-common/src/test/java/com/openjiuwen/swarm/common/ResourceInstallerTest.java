/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ResourceInstallerTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void install_whenDestinationExists_preservesItUnlessOverwriteIsExplicit() throws IOException {
        ResourceInstaller installer = new ResourceInstaller();
        Path destination = temporaryDirectory.resolve("config.yaml");
        Files.writeString(destination, "user-value", StandardCharsets.UTF_8);

        ResourceInstaller.InstallOutcome skipped = installer.install("config.yaml", destination, false);
        assertThat(skipped.installed()).isFalse();
        assertThat(Files.readString(destination)).isEqualTo("user-value");

        ResourceInstaller.InstallOutcome installed = installer.install("config.yaml", destination, true);
        assertThat(installed.installed()).isTrue();
        assertThat(Files.readString(destination)).contains("preferred_language");
    }

    @Test
    void installTree_whenSkillsRequested_extractsNoBuiltInSkills() throws IOException {
        ResourceInstaller installer = new ResourceInstaller();
        Path skills = temporaryDirectory.resolve("skills");

        ResourceInstaller.InstallReport report = installer.installTree("agent/workspace/skills", skills, false);

        assertThat(report.installed()).isEmpty();
        assertThat(skills).isEmptyDirectory();
        assertThat(skills.resolve("project-maintainer")).doesNotExist();
    }

    @Test
    void install_whenParentContainsSymlink_rejectsTraversal() throws IOException {
        Path real = temporaryDirectory.resolve("real");
        Path link = temporaryDirectory.resolve("link");
        Files.createDirectories(real);
        try {
            Files.createSymbolicLink(link, real);
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException e) {
            org.junit.jupiter.api.Assumptions.abort(
                    "Symbolic link creation is unavailable in this environment: " + e);
        }

        assertThatThrownBy(() -> new ResourceInstaller().install("config.yaml", link.resolve("config.yaml"), true))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("symbolic link");
    }
}
