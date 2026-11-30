/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.asset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.da.assembly.DaAssetException;
import com.openjiuwen.da.assembly.TemplateContent;

import org.junit.jupiter.api.Test;

/**
 * ControlledTemplateStore 单测：受控副本与元数据加载、钉死版本校验。
 *
 * @since 0.1.1
 */
class ControlledTemplateStoreTest {
    private static final String META_YAML = "base-core-version: \"0.1.15\"\ndrift-checks:\n"
            + "  - date: \"2026-09-16\"\n    conclusion: \"follow\"\n    rationale: \"initial copy\"\n";

    @Test
    void load_validMeta_returnsContentWithPinnedVersion() {
        // Given
        ControlledTemplateStore store = new ControlledTemplateStore("template text", META_YAML);
        // When
        TemplateContent content = store.load();
        // Then
        assertThat(content.text()).isEqualTo("template text");
        assertThat(content.baseCoreVersion()).isEqualTo("0.1.15");
        assertThat(content.driftChecks()).hasSize(1);
        assertThat(content.driftChecks().get(0).conclusion()).isEqualTo("follow");
        assertThat(store.pinnedCoreVersion()).isEqualTo("0.1.15");
    }

    @Test
    void load_blankTemplate_throwsDaAssetException() {
        // Given
        ControlledTemplateStore store = new ControlledTemplateStore("  ", META_YAML);
        // When / Then
        assertThatThrownBy(store::load).isInstanceOf(DaAssetException.class)
                .hasMessageContaining("missing or blank");
    }

    @Test
    void load_missingBaseCoreVersion_throwsDaAssetException() {
        // Given
        ControlledTemplateStore store = new ControlledTemplateStore("template text", "drift-checks: []\n");
        // When / Then
        assertThatThrownBy(store::load).isInstanceOf(DaAssetException.class)
                .hasMessageContaining("base-core-version");
    }

    @Test
    void load_noDriftChecks_returnsEmptyList() {
        // Given
        ControlledTemplateStore store = new ControlledTemplateStore("template text",
                "base-core-version: \"0.1.15\"\n");
        // When
        TemplateContent content = store.load();
        // Then
        assertThat(content.driftChecks()).isEmpty();
    }

    @Test
    void load_commentOnlyMetaYaml_throwsDaAssetExceptionWithAssetName() {
        // Given：纯注释文档（解析失败，错误必须带资产名而非 NPE）
        ControlledTemplateStore store = new ControlledTemplateStore("template text", "# only a comment\n");
        // When / Then
        assertThatThrownBy(store::load).isInstanceOf(DaAssetException.class)
                .hasMessageContaining("controlled-template");
    }

    @Test
    void load_nullLiteralMetaYaml_throwsDaAssetExceptionEmpty() {
        // Given：null 字面量文档（SnakeYAML 产出 null，必须转为带资产名的 DaAssetException）
        ControlledTemplateStore store = new ControlledTemplateStore("template text", "~\n");
        // When / Then
        assertThatThrownBy(store::load).isInstanceOf(DaAssetException.class)
                .hasMessageContaining("metadata empty");
    }
}
