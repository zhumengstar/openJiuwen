/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.assembly;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

/**
 * 跨实例工作空间访问校验测试（设计文档 §7.4 CrossInstanceWorkspaceAccessTest）.
 *
 * <p>验证 {@link WorkspaceAccessValidator} 的路径前缀校验逻辑：
 * 绝对路径规范化、相对路径解析、符号链接边界（normalize 级别）、
 * 正常路径（同实例工作空间内）不误拦截。</p>
 */
@DisplayName("跨实例工作空间访问校验测试")
class CrossInstanceWorkspaceAccessTest {
    @TempDir
    Path workspaceParent;

    private String workspaceRootA;
    private String workspaceRootB;

    @BeforeEach
    void setUp() {
        workspaceRootA = workspaceParent.resolve("code-assistant").toString();
        workspaceRootB = workspaceParent.resolve("data-assistant").toString();
    }

    @Test
    @DisplayName("同实例工作空间内相对路径 → 校验通过")
    void validate_relativePathWithinWorkspace_pass() {
        assertDoesNotThrow(() ->
                WorkspaceAccessValidator.validate("src/main/App.java", workspaceRootA));
    }

    @Test
    @DisplayName("同实例工作空间内子目录相对路径 → 校验通过")
    void validate_subdirectoryRelativePath_pass() {
        assertDoesNotThrow(() ->
                WorkspaceAccessValidator.validate("docs/guide/readme.md", workspaceRootA));
    }

    @Test
    @DisplayName("跨实例工作空间绝对路径 → 抛出 EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS")
    void validate_crossInstanceAbsolutePath_throws() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> WorkspaceAccessValidator.validate(
                        Path.of(workspaceRootB).resolve("data.csv").toString(), workspaceRootA));
        assertTrue(ex.getMessage().contains("EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS"));
        assertTrue(ex.getMessage().contains(workspaceRootB));
    }

    @Test
    @DisplayName("路径遍历攻击（../）逃逸工作空间 → 抛出 EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS")
    void validate_pathTraversal_throws() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> WorkspaceAccessValidator.validate("../../../etc/passwd", workspaceRootA));
        assertTrue(ex.getMessage().contains("EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS"));
    }

    @Test
    @DisplayName("路径遍历到其他实例工作空间 → 抛出 EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS")
    void validate_pathTraversalToOtherInstance_throws() {
        String traversalPath = "../data-assistant/secret.txt";
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> WorkspaceAccessValidator.validate(traversalPath, workspaceRootA));
        assertTrue(ex.getMessage().contains("EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS"));
    }

    @Test
    @DisplayName("同实例工作空间根目录本身 → 校验通过")
    void validate_workspaceRootItself_pass() {
        assertDoesNotThrow(() ->
                WorkspaceAccessValidator.validate(".", workspaceRootA));
    }

    @Test
    @DisplayName("null 或空 targetPath → 不校验，直接通过")
    void validate_nullOrEmptyTargetPath_pass() {
        assertDoesNotThrow(() -> WorkspaceAccessValidator.validate(null, workspaceRootA));
        assertDoesNotThrow(() -> WorkspaceAccessValidator.validate("", workspaceRootA));
    }

    @Test
    @DisplayName("null 或空 workspaceRoot → 不校验，直接通过（单实例兼容）")
    void validate_nullOrEmptyWorkspaceRoot_pass() {
        assertDoesNotThrow(() -> WorkspaceAccessValidator.validate("some/path", null));
        assertDoesNotThrow(() -> WorkspaceAccessValidator.validate("some/path", ""));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    @DisplayName("Windows 风格路径分隔符 → 校验通过")
    void validate_windowsPathSeparator_pass() {
        assertDoesNotThrow(() ->
                WorkspaceAccessValidator.validate("src\\main\\App.java",
                        "D:\\data\\workspaces\\code-assistant"));
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    @DisplayName("Windows 跨实例绝对路径 → 抛出 EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS")
    void validate_windowsCrossInstancePath_throws() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> WorkspaceAccessValidator.validate(
                        "D:\\data\\workspaces\\data-assistant\\data.csv",
                        "D:\\data\\workspaces\\code-assistant"));
        assertTrue(ex.getMessage().contains("EDPA_CROSS_INSTANCE_WORKSPACE_ACCESS"));
    }
}
