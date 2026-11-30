/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 验证 SkillAssets 的行为及回归场景。
 *
 * @since 0.1.0
 */
class SkillAssetsTest {
    @TempDir
    Path temporary;

    @Test
    void deployDirSymlinkIsResolvedWithoutChangingRelativeResourceNames() throws Exception {
        Path release = Files.createDirectories(temporary.resolve("release"));
        Path root = createAssets(release.resolve("assets/example/skills"));
        Path current = link(temporary.resolve("current"), release);
        var assets = new SkillAssets(current.resolve("assets/example/skills").toString(), "entry");
        assertThat(assets.root()).isEqualTo(root.toRealPath().toString());
        assertThat(assets.entry()).contains("name: entry");
        assertThat(assets.script("option/scripts/process.py")).isEqualTo("process");
    }

    @Test
    void missingEntryReportsConfiguredRootAndRealRoot() throws Exception {
        Path root = Files.createDirectories(temporary.resolve("assets"));
        assertThatThrownBy(() -> new SkillAssets(root.toString(), "entry"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Skill 入口加载失败")
                .hasMessageContaining("configuredRoot=" + root).hasMessageContaining("realRoot=" + root.toRealPath())
                .hasMessageContaining("entry=entry/SKILL.md").hasRootCauseMessage(
                        "未授权的 Skill 资源: reason=not_loaded, root=" + root.toRealPath()
                                + (", resource=entry/SKILL.md, loadedFileCount=0; 检查文件是否已部署、"
                                        + "大小写、相对路径及目录软链接（不递归跟随）"));
    }

    @Test
    void snapshotStillDeniesMissingResourcesAndTraversal() throws Exception {
        Path root = createAssets(temporary.resolve("assets"));
        var assets = new SkillAssets(root.toString(), "entry");
        assertThatThrownBy(() -> assets.script("old/scripts/process.py")).hasMessageContaining("reason=not_loaded")
                .hasMessageContaining("resource=old/scripts/process.py");
        assertThatThrownBy(() -> assets.read("../secret.md")).hasMessageContaining("reason=outside_root");
        Files.writeString(root.resolve("late.py"), "late");
        assertThatThrownBy(() -> assets.script("late.py")).hasMessageContaining("reason=not_loaded");
        Files.delete(root.resolve("option/scripts/process.py"));
        assertThat(assets.script("option/scripts/process.py")).isEqualTo("process");
    }

    @Test
    void contractFileLoadsRuntimeSectionsAndRequiresInputAndResult() throws Exception {
        Path root = createAssets(temporary.resolve("contracts-assets"));
        Files.createDirectories(root.resolve("contracts"));
        Files.writeString(root.resolve("contracts/example.yml"), """
                input:
                  type: object
                  properties: {}
                  required: []
                result:
                  type: object
                  properties:
                    private_value: {type: string}
                  required: [private_value]
                summary:
                  type: object
                  properties:
                    label: {type: string}
                  required: [label]
                """);
        Files.writeString(root.resolve("contracts/missing-result.yml"), "input: {type: object}\n");
        var assets = new SkillAssets(root.toString(), "entry");

        assertThat(assets.contract("contracts/example.yml")).containsKeys("input", "result", "summary");
        assertThatThrownBy(() -> assets.contract("contracts/missing-result.yml"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("必须包含 input 和 result");
    }

    @Test
    void nestedDirectorySymlinksAreNotImplicitlyAuthorized() throws Exception {
        Path root = createAssets(temporary.resolve("assets"));
        link(root.resolve("alias"), root.resolve("option"));
        var assets = new SkillAssets(root.toString(), "entry");
        assertThatThrownBy(() -> assets.script("alias/scripts/process.py"))
                .hasMessageContaining("reason=not_loaded").hasMessageContaining("目录软链接");
        assertThat(assets.script("option/scripts/process.py")).isEqualTo("process");
    }

    @Test
    void fileSymlinkEscapingRootIsStillRejected() throws Exception {
        Path root = createAssets(temporary.resolve("assets"));
        Path external = Files.writeString(temporary.resolve("external.py"), "private");
        link(root.resolve("external.py"), external);
        assertThatThrownBy(() -> new SkillAssets(root.toString(), "entry"))
                .hasMessageContaining("Skill 资产越界或超限");
    }

    @Test
    void blankRootAndFileInsteadOfDirectoryFailClearly() throws Exception {
        assertThatThrownBy(() -> new SkillAssets("", "entry")).hasMessageContaining("必须配置 Skill 根目录");
        Path file = Files.writeString(temporary.resolve("file.md"), "file");
        assertThatThrownBy(() -> new SkillAssets(file.toString(), "entry")).hasMessageContaining("必须是目录");
    }

    private Path createAssets(Path root) throws IOException {
        Files.createDirectories(root.resolve("entry"));
        Files.createDirectories(root.resolve("option/scripts"));
        Files.writeString(root.resolve("entry/SKILL.md"), "---\nname: entry\ndescription: test\n---\nentry");
        Files.writeString(root.resolve("option/scripts/process.py"), "process");
        return root;
    }

    private Path link(Path path, Path target) throws IOException {
        try {
            return Files.createSymbolicLink(path, target);
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException exception) {
            assumeTrue(false, "当前环境无法创建符号链接: " + exception.getMessage());
            throw exception;
        }
    }
}
