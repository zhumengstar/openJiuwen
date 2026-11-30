/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.da.assembly.DaAssetException;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * DaGuardrailAssembler 单测：形状翻译、非法级别拒绝、合并取严。
 *
 * @since 0.1.1
 */
class DaGuardrailAssemblerTest {
    private static final String FRAMEWORK_YAML = "enabled: true\ndefaults:\n  \"*\": allow\ntools:\n"
            + "  bash: ask\n  delete_file: deny\n";

    private final DaGuardrailAssembler assembler = new DaGuardrailAssembler();

    @Test
    @SuppressWarnings("unchecked")
    void translate_validYaml_producesPermissionsSnapshot() {
        // Given / When
        Map<String, Object> snapshot = assembler.translate(FRAMEWORK_YAML, "framework");
        // Then
        assertThat(snapshot.get("enabled")).isEqualTo(Boolean.TRUE);
        Map<String, String> tools = (Map<String, String>) snapshot.get("tools");
        assertThat(tools).containsEntry("bash", "ask").containsEntry("delete_file", "deny");
        Map<String, String> defaults = (Map<String, String>) snapshot.get("defaults");
        assertThat(defaults).containsEntry("*", "allow");
    }

    @Test
    void translate_invalidLevel_throwsDaAssetException() {
        // Given
        String yaml = "enabled: true\ntools:\n  bash: maybe\n";
        // When / Then
        assertThatThrownBy(() -> assembler.translate(yaml, "bad")).isInstanceOf(DaAssetException.class)
                .hasMessageContaining("must-be-allow-ask-or-deny");
    }

    @Test
    void translate_malformedYaml_throwsDaAssetException() {
        // Given
        String yaml = "enabled: [unclosed";
        // When / Then
        assertThatThrownBy(() -> assembler.translate(yaml, "bad")).isInstanceOf(DaAssetException.class)
                .hasMessageContaining("parse failed");
    }

    @Test
    @SuppressWarnings("unchecked")
    void mergeStricter_overlayDenyWinsOverBaseAsk() {
        // Given
        Map<String, Object> base = assembler.translate(FRAMEWORK_YAML, "framework");
        Map<String, Object> overlay = assembler.translate(
                "enabled: false\ntools:\n  bash: deny\n  new_tool: allow\n", "scenario:x");
        // When
        Map<String, Object> merged = assembler.mergeStricter(base, overlay);
        // Then：deny > ask；新增键并入；enabled 任一为 true 即 true
        Map<String, String> tools = (Map<String, String>) merged.get("tools");
        assertThat(tools).containsEntry("bash", "deny").containsEntry("delete_file", "deny")
                .containsEntry("new_tool", "allow");
        assertThat(merged.get("enabled")).isEqualTo(Boolean.TRUE);
    }

    @Test
    @SuppressWarnings("unchecked")
    void mergeStricter_baseDenyKeepsOverOverlayAllow() {
        // Given
        Map<String, Object> base = assembler.translate(FRAMEWORK_YAML, "framework");
        Map<String, Object> overlay = assembler.translate("tools:\n  delete_file: allow\n", "scenario:x");
        // When
        Map<String, Object> merged = assembler.mergeStricter(base, overlay);
        // Then：框架级 deny 不被场景级 allow 放松
        Map<String, String> tools = (Map<String, String>) merged.get("tools");
        assertThat(tools).containsEntry("delete_file", "deny");
    }
}
