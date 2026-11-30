/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

/**
 * PromptAssemblyLine 单测：开关两态与装配流程。
 *
 * @since 0.1.1
 */
class PromptAssemblyLineTest {
    private static final String TEMPLATE_TEXT = "template text";
    private static final String CLAUSE_TEXT = "clause text";

    @Test
    void assembleIfEnabled_disabled_returnsEmptyAndDoesNotTouchSources() {
        // Given：开关关闭，模板源/条款源被访问即失败
        PromptTemplateSource templateSource = () -> {
            throw new DaAssetException("template source must not be touched when disabled");
        };
        PromptClauseSource clauseSource = () -> {
            throw new DaAssetException("clause source must not be touched when disabled");
        };
        PromptAssembler assembler = (template, clauses) -> "should-not-run";
        PromptAssemblyLine line = new PromptAssemblyLine(templateSource, clauseSource, assembler,
                (prompt, context) -> {
                }, false);
        // When
        Optional<String> result = line.assembleIfEnabled();
        // Then
        assertThat(result).isEmpty();
        assertThat(line.isEnabled()).isFalse();
    }

    @Test
    void assembleIfEnabled_enabled_assemblesTemplateWithClauses() {
        // Given：开关开启
        PromptTemplateSource templateSource = () -> new TemplateContent(TEMPLATE_TEXT, "0.1.15", List.of());
        PromptClauseSource clauseSource = () -> List.of(
                new ClauseContent("c1", CLAUSE_TEXT, "en", InjectionTargets.SYSTEM_PROMPT, "hard", "1.0.0", List.of()));
        PromptAssembler assembler = (template, clauses) -> template.text() + "|" + clauses.get(0).text();
        PromptAssemblyLine line = new PromptAssemblyLine(templateSource, clauseSource, assembler,
                (prompt, context) -> {
                }, true);
        // When
        Optional<String> result = line.assembleIfEnabled();
        // Then
        assertThat(result).contains(TEMPLATE_TEXT + "|" + CLAUSE_TEXT);
        assertThat(line.isEnabled()).isTrue();
        assertThat(line.getInjector()).isNotNull();
    }

    @Test
    void assembleIfEnabled_presenceMarkerMissing_throwsDaAssetException() {
        // Given：条款声明的在场性关键词不出现在装配成品中（装配器丢条款的场景）
        PromptTemplateSource templateSource = () -> new TemplateContent(TEMPLATE_TEXT, "0.1.15", List.of());
        PromptClauseSource clauseSource = () -> List.of(
                new ClauseContent("c1", CLAUSE_TEXT, "en", InjectionTargets.SYSTEM_PROMPT, "hard", "1.0.0",
                        List.of("never-present-marker")));
        PromptAssembler assembler = (template, clauses) -> template.text();
        PromptAssemblyLine line = new PromptAssemblyLine(templateSource, clauseSource, assembler,
                (prompt, context) -> {
                }, true);
        // When / Then：在场性校验失败，装配 fail-fast
        assertThatThrownBy(line::assembleIfEnabled).isInstanceOf(DaAssetException.class)
                .hasMessageContaining("presence marker missing");
    }

    @Test
    void assembleIfEnabled_enabledWithoutClauses_assemblesTemplateOnly() {
        // Given：开关开启但无已启用条款
        PromptTemplateSource templateSource = () -> new TemplateContent(TEMPLATE_TEXT, "0.1.15", List.of());
        PromptAssemblyLine line = new PromptAssemblyLine(templateSource, List::of,
                (template, clauses) -> template.text(), (prompt, context) -> {
                }, true);
        // When
        Optional<String> result = line.assembleIfEnabled();
        // Then
        assertThat(result).contains(TEMPLATE_TEXT);
    }
}
