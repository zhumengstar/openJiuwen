/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorkspaceBootstrapResourcesTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void prepareWorkspace_whenRunTwice_preparesEmptySkillsDirectoryAndPreservesUserEnvironment() throws IOException {
        Path configDirectory = temporaryDirectory.resolve("config");
        Files.createDirectories(configDirectory);
        Path environmentFile = configDirectory.resolve(".env");
        Files.writeString(environmentFile, "API_KEY=user-secret\n");

        WorkspaceBootstrap.prepareWorkspace(false, "zh", temporaryDirectory);
        WorkspaceBootstrap.prepareWorkspace(false, "en", temporaryDirectory);

        assertThat(Files.readString(environmentFile)).isEqualTo("API_KEY=user-secret\n");
        assertThat(temporaryDirectory.resolve("agent/workspace/skills/skills_state.json"))
                .isRegularFile();
        assertThat(temporaryDirectory.resolve("agent/workspace/skills/financial-document-parser"))
                .doesNotExist();
        assertThat(temporaryDirectory.resolve("agent/workspace/AGENT.md")).isRegularFile();
        assertThat(Files.readString(configDirectory.resolve("config.yaml")))
                .contains("preferred_language: en");
    }
}
