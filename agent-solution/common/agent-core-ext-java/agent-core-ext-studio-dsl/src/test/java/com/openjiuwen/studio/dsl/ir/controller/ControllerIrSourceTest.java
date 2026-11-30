/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * ControllerIrSource 测试（FEAT-031 §7）：isPublished 判定（oracle is_ir_published 语义）、
 * Map 源字段注入与输入不可变、bundle 源 manifest 定位与路径逃逸拒绝。
 *
 * @since 0.1.2
 */
class ControllerIrSourceTest {
    @TempDir
    Path bundleDir;

    @TempDir
    Path outsideDir;

    // —— isPublished 规则（oracle is_ir_published 原样语义） ——
    @Test
    void isPublishedTrueForTimestampSuffix() {
        assertThat(ControllerIrSource.isPublished("workflow/ir/controller_1726123456789")).isTrue();
    }

    @Test
    void isPublishedTrueForExtensionSuffix() {
        // oracle 先剥文件扩展名再切 "_"（open_utils.is_ir_published 原样语义）
        assertThat(ControllerIrSource.isPublished("ir/controller_1726123456789.json")).isTrue();
    }

    @Test
    void isPublishedFalseForPlainNameAndNull() {
        assertThat(ControllerIrSource.isPublished("ir/agent.json")).isFalse();
        assertThat(ControllerIrSource.isPublished(null)).isFalse();
    }

    @Test
    void isPublishedFalseForDottedNamePerOracleFirstDot() {
        // issue #436 裁决（方案二）：basename 截到第一个点（oracle open_utils.py split(".")[0]），
        // 文件名本体含点时 13 位时间戳被截掉 → 未发布；L2 §4.4 已按 oracle 口径修订
        assertThat(ControllerIrSource.isPublished("ir/name.with.dot_1780000000000.json")).isFalse();
    }

    // —— MapControllerIrSource ——

    @Test
    void mapSourceLoadsAndInjectsFields() {
        Map<String, Object> childIr = new HashMap<>();
        childIr.put("agentId", "child");
        ControllerIrSource source = new ControllerIrSource.MapControllerIrSource(
                Map.of("workflow/ir/child_1726123456789", childIr));

        Map<String, Object> loaded = source.load("workflow/ir/child_1726123456789");

        assertThat(loaded).containsEntry("agentId", "child");
        assertThat(loaded).containsEntry("ir_path", "workflow/ir/child_1726123456789");
        assertThat(loaded).containsEntry("is_published", true);
    }

    @Test
    void mapSourceDoesNotMutateInput() {
        Map<String, Object> childIr = new HashMap<>();
        childIr.put("agentId", "child");
        ControllerIrSource source = new ControllerIrSource.MapControllerIrSource(Map.of("ir/child.json", childIr));

        source.load("ir/child.json");

        assertThat(childIr).doesNotContainKeys("ir_path", "is_published");
    }

    @Test
    void mapSourceMissingPathFails() {
        ControllerIrSource source = new ControllerIrSource.MapControllerIrSource(Map.of());
        assertThatThrownBy(() -> source.load("ir/missing.json"))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_REFERENCE_MISSING));
    }

    // —— BundleControllerIrSource ——

    private void writeBundle(String key, String localRel, String content) throws IOException {
        Files.createDirectories(bundleDir.resolve("ir"));
        Files.writeString(bundleDir.resolve(localRel), content);
        Files.writeString(bundleDir.resolve("manifest.json"),
                "{\"irPathToLocal\":{\"" + key + "\":\"" + localRel + "\"}}");
    }

    @Test
    void bundleSourceLoadsViaManifest() throws IOException {
        writeBundle("workflow/ir/child_1726123456789", "ir/child.json",
                "{\"agentId\":\"child\"}");
        ControllerIrSource source = new ControllerIrSource.BundleControllerIrSource(bundleDir);

        Map<String, Object> loaded = source.load("workflow/ir/child_1726123456789");

        assertThat(loaded).containsEntry("agentId", "child");
        assertThat(loaded).containsEntry("ir_path", "workflow/ir/child_1726123456789");
        assertThat(loaded).containsEntry("is_published", true);
    }

    @Test
    void bundleSourceMissingKeyFails() throws IOException {
        writeBundle("workflow/ir/child", "ir/child.json", "{\"agentId\":\"child\"}");
        ControllerIrSource source = new ControllerIrSource.BundleControllerIrSource(bundleDir);

        assertThatThrownBy(() -> source.load("workflow/ir/other"))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_REFERENCE_MISSING));
    }

    @Test
    void bundleSourceRejectsPathEscape() throws IOException {
        // manifest 把 key 映射到逃逸 bundle 根的相对路径
        writeBundle("evil", "../outside.json", "{\"agentId\":\"evil\"}");
        Files.writeString(bundleDir.resolve("outside.json"), "{\"agentId\":\"evil\"}");
        ControllerIrSource source = new ControllerIrSource.BundleControllerIrSource(bundleDir);

        assertThatThrownBy(() -> source.load("evil"))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_REFERENCE_MISSING));
    }

    @Test
    void bundleSourceRejectsSymlinkEscape() throws IOException {
        // 中间目录 ir 是指向外部目录的 symlink：词法 startsWith 通过、末段非 symlink，实解析逃逸被拒
        Files.writeString(outsideDir.resolve("child.json"), "{\"agentId\":\"child\"}");
        try {
            Files.createSymbolicLink(bundleDir.resolve("ir"), outsideDir.toAbsolutePath());
        } catch (UnsupportedOperationException | IOException e) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "symlink not supported: " + e);
        }
        Files.writeString(bundleDir.resolve("manifest.json"),
                "{\"irPathToLocal\":{\"workflow/ir/child_1726123456789\":\"ir/child.json\"}}");
        ControllerIrSource source = new ControllerIrSource.BundleControllerIrSource(bundleDir);

        assertThatThrownBy(() -> source.load("workflow/ir/child_1726123456789"))
                .isInstanceOfSatisfying(ControllerIrAssembleException.class,
                        ex -> assertThat(ex.code())
                                .isEqualTo(ControllerIrAssembleException.CONTROLLER_IR_REFERENCE_MISSING));
    }
}
