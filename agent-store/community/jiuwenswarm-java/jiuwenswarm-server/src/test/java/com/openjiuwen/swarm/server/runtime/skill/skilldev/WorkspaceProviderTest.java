/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tests for {@link WorkspaceProvider}.
 */
class WorkspaceProviderTest {

    @Test
    @DisplayName("getLocalPath returns baseDir/taskId")
    void getLocalPathReturnsBaseTask(@TempDir Path tmp) {
        WorkspaceProvider ws = new WorkspaceProvider(tmp);
        Path p = ws.getLocalPath("t1");
        assertThat(p).isEqualTo(tmp.resolve("t1"));
    }

    @Test
    @DisplayName("ensureLocal creates the four standard sub-dirs")
    void ensureLocalCreatesSubDirs(@TempDir Path tmp) {
        WorkspaceProvider ws = new WorkspaceProvider(tmp);
        Path root = ws.ensureLocal("t1").join();
        assertThat(root).isEqualTo(tmp.resolve("t1"));
        assertThat(root.resolve("resources").toFile().exists()).isTrue();
        assertThat(root.resolve("skill").toFile().exists()).isTrue();
        assertThat(root.resolve("evals").toFile().exists()).isTrue();
        assertThat(root.resolve("output").toFile().exists()).isTrue();
    }

    @Test
    @DisplayName("syncToRemote is a no-op that completes normally")
    void syncToRemoteIsNoop(@TempDir Path tmp) {
        WorkspaceProvider ws = new WorkspaceProvider(tmp);
        ws.syncToRemote("t1").join();
        // No file should be created by syncToRemote in the local impl.
        assertThat(tmp.toFile().listFiles()).isNullOrEmpty();
    }

    @Test
    @DisplayName("string baseDir path is accepted")
    void stringConstructor(@TempDir Path tmp) {
        WorkspaceProvider ws = new WorkspaceProvider(tmp.toString());
        Path p = ws.getLocalPath("t1");
        assertThat(p).isEqualTo(tmp.resolve("t1"));
    }
}
