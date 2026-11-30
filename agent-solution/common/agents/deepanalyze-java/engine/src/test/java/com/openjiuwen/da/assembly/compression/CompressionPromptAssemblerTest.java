/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.compression;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.da.assembly.ClauseContent;
import com.openjiuwen.da.assembly.DaAssetException;
import com.openjiuwen.da.assembly.InjectionTargets;
import com.openjiuwen.da.assembly.TemplateContent;
import com.openjiuwen.da.assembly.asset.ResourceText;
import com.openjiuwen.da.assembly.drift.TemplateDriftChecker;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * CompressionPromptAssembler 单测：OUTPUT RULES 落点注入、占位符校验、模板零改写。
 *
 * @since 0.1.1
 */
class CompressionPromptAssemblerTest {
    private static final String CONTROLLED_COPY_LOCATION =
            "classpath:prompt-assets/templates/compression/default-compression-prompt.en.txt";

    private final CompressionPromptAssembler assembler = new CompressionPromptAssembler();

    @Test
    void assemble_integrityClause_injectsIntoOutputRules() {
        // Given：真实受控副本 + 完整性条款
        String copy = ResourceText.read(CONTROLLED_COPY_LOCATION);
        ClauseContent clause = new ClauseContent("compression-integrity", "CLAUSE-MARKER integrity text", "en",
                InjectionTargets.COMPRESSION_OUTPUT_RULES, "hard", "1.0.0", List.of());
        // When
        String assembled = assembler.assemble(new TemplateContent(copy, "0.1.15", List.of()), List.of(clause));
        // Then：占位符保留、条款落在 OUTPUT RULES 区内、模板全文逐段未改写
        assertThat(assembled).contains(CompressionPromptAssembler.TARGET_TOKENS_PLACEHOLDER);
        assertThat(assembled).contains("CLAUSE-MARKER integrity text");
        int rulesIndex = assembled.indexOf("## OUTPUT RULES");
        int clauseIndex = assembled.indexOf("CLAUSE-MARKER integrity text");
        assertThat(clauseIndex).isGreaterThan(rulesIndex);
        assertThat(assembled).startsWith(copy.substring(0, rulesIndex));
    }

    @Test
    void assemble_noClauses_returnsTemplateUnchanged() {
        // Given / When
        String copy = ResourceText.read(CONTROLLED_COPY_LOCATION);
        String assembled = assembler.assemble(new TemplateContent(copy, "0.1.15", List.of()), List.of());
        // Then：零条款时成品与模板逐字节一致
        assertThat(assembled).isEqualTo(copy);
    }

    @Test
    void assemble_controlledCopyRemainsOriginalAfterCoreUpgrade() {
        // 升级 core 不改写 DA 明确选择的 0.1.15 受控模板。
        String copy = ResourceText.read(CONTROLLED_COPY_LOCATION);
        assertThat(copy).contains("## OUTPUT RULES");
        assertThat(copy).isNotEqualTo(TemplateDriftChecker.readCoreDefaultPrompt());
    }

    @Test
    void assemble_wrongInjectionTarget_throwsDaAssetException() {
        // Given
        String copy = ResourceText.read(CONTROLLED_COPY_LOCATION);
        ClauseContent clause = new ClauseContent("anti-hallucination", "text", "en",
                InjectionTargets.SYSTEM_PROMPT, "hard", "1.0.0", List.of());
        TemplateContent template = new TemplateContent(copy, "0.1.15", List.of());
        List<ClauseContent> clauses = List.of(clause);
        // When / Then
        assertThatThrownBy(() -> assembler.assemble(template, clauses))
                .isInstanceOf(DaAssetException.class).hasMessageContaining("injection-target mismatch");
    }

    @Test
    void assemble_missingPlaceholder_throwsDaAssetException() {
        // Given：占位符被改写的模板
        String copy = ResourceText.read(CONTROLLED_COPY_LOCATION);
        String tampered = copy.replace(CompressionPromptAssembler.TARGET_TOKENS_PLACEHOLDER, "1800 tokens");
        TemplateContent template = new TemplateContent(tampered, "0.1.15", List.of());
        // When / Then
        assertThatThrownBy(() -> assembler.assemble(template, List.of()))
                .isInstanceOf(DaAssetException.class).hasMessageContaining("placeholder missing");
    }

    @Test
    void assemble_missingOutputRulesSection_throwsDaAssetException() {
        // Given
        TemplateContent template = new TemplateContent(
                "no sections here " + CompressionPromptAssembler.TARGET_TOKENS_PLACEHOLDER, "0.1.15", List.of());
        // When / Then
        assertThatThrownBy(() -> assembler.assemble(template, List.of()))
                .isInstanceOf(DaAssetException.class).hasMessageContaining("section missing");
    }
}
