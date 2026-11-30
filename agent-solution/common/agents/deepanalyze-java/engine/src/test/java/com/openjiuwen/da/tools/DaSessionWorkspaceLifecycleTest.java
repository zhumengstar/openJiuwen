/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.toolcontext.DaToolContext;
import com.openjiuwen.da.toolcontext.DaToolContextHolder;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 会话工作区目录生命周期：有会话时创建会话段，无会话时保持基础根原状。
 */
class DaSessionWorkspaceLifecycleTest {
    @TempDir
    Path tempDir;

    /**
     * 每例后清 ThreadLocal（置入的伪会话不泄漏到后续测试）。
     */
    @AfterEach
    void clearSession() {
        DaToolContextHolder.clear();
    }

    /**
     * 有会话时 effectiveRoot 创建会话段目录，不依赖预先执行 shell。
     */
    @Test
    void effectiveRootCreatesSessionDirectoryWithoutShell() {
        DaToolContextHolder.set(new DaToolContext("session-a", "tenant-a", List.of()));
        Path base = tempDir.resolve("ws-base");

        Path effective = DaSessionWorkspace.effectiveRoot(base);

        assertThat(effective).as("会话段应在基础根下").startsWith(base.toAbsolutePath().normalize());
        assertThat(Files.isDirectory(effective)).as("会话段目录应被创建，无需先跑 shell").isTrue();
    }

    /**
     * 无会话时不替调用方创建基础根，保留缺失根检查的原始判定条件。
     */
    @Test
    void noSessionKeepsBaseRootUntouched() {
        Path missing = tempDir.resolve("never-created");

        Path result = DaSessionWorkspace.effectiveRoot(missing);

        assertThat(result).isEqualTo(missing.toAbsolutePath().normalize());
        assertThat(Files.isDirectory(result)).as("无会话时不得创建基础根").isFalse();
    }
}
