/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * tool-metadata 治理面装载契约测试（《DA工具交付约定》§2.5 判据）。
 */
class ToolMetadataLoaderTest {
    private static final String VALID = """
            tools:
              - name: kb_search
                channel: embedded
                domain: 知识库与检索
                risk-level: allow
                default-visibility: conditional
                conditional-on: [knowledge-base-context]
                ts-source: tool-setup.ts:275
              - name: bash
                channel: builtin
                risk-level: ask
                default-visibility: visible
            """;

    @Test
    void governanceRowsLoadInOrder() {
        List<ToolContract> contracts = ToolMetadataLoader.load(VALID);
        assertThat(contracts).extracting(ToolContract::name).containsExactly("kb_search", "bash");
        assertThat(contracts.get(0).channel()).isEqualTo("embedded");
        assertThat(contracts.get(0).defaultVisibility()).isEqualTo("conditional");
        assertThat(contracts.get(0).conditionalOn()).containsExactly("knowledge-base-context");
        assertThat(contracts.get(1).channel()).isEqualTo("builtin");
        assertThat(contracts.get(1).riskLevel()).isEqualTo("ask");
        assertThat(contracts.get(1).conditionalOn()).isEmpty();
    }

    @Test
    void emptyToolsArrayIsLegal() {
        assertThat(ToolMetadataLoader.load("tools: []")).isEmpty();
    }

    @Test
    void badChannelFailsFast() {
        assertThatThrownBy(() -> ToolMetadataLoader.load("""
                tools: [{name: kb_search, channel: java, risk-level: allow, default-visibility: visible}]
                """)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("channel");
    }

    @Test
    void badRiskFailsFast() {
        assertThatThrownBy(() -> ToolMetadataLoader.load("""
                tools: [{name: kb_search, channel: embedded, risk-level: read-only, default-visibility: visible}]
                """)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("risk-level");
    }

    @Test
    void badVisibilityFailsFast() {
        assertThatThrownBy(() -> ToolMetadataLoader.load("""
                tools: [{name: kb_search, channel: embedded, risk-level: allow, default-visibility: default-on}]
                """)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("default-visibility");
    }

    @Test
    void conditionalWithoutConditionFailsFast() {
        assertThatThrownBy(() -> ToolMetadataLoader.load("""
                tools: [{name: kb_search, channel: embedded, risk-level: allow, default-visibility: conditional}]
                """)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("conditional-on");
    }

    @Test
    void nonSnakeCaseNameFailsFast() {
        assertThatThrownBy(() -> ToolMetadataLoader.load("""
                tools: [{name: KbSearch, channel: embedded, risk-level: allow, default-visibility: visible}]
                """)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("snake_case");
    }

    @Test
    void duplicateNameFailsFast() {
        assertThatThrownBy(() -> ToolMetadataLoader.load("""
                tools:
                  - {name: kb_search, channel: embedded, risk-level: allow, default-visibility: visible}
                  - {name: kb_search, channel: embedded, risk-level: allow, default-visibility: visible}
                """)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("duplicate");
    }

    @Test
    void malformedMetadataVersionFailsFast() {
        assertThatThrownBy(() -> ToolMetadataLoader.load("metadata-version: \"abc\"\ntools: []"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("metadata-version");
    }
}
