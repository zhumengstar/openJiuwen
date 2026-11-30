/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.sysprompt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.da.assembly.ClauseContent;
import com.openjiuwen.da.assembly.DaAssetException;
import com.openjiuwen.da.assembly.InjectionTargets;
import com.openjiuwen.da.assembly.TemplateContent;
import com.openjiuwen.da.assembly.asset.ResourceText;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * DaSystemPromptAssembler 单测：基础段落 + 条款拼装与落点校验。
 *
 * @since 0.1.1
 */
class DaSystemPromptAssemblerTest {
    private static final String BASE_TEXT = "base system prompt body";

    private final DaSystemPromptAssembler assembler = new DaSystemPromptAssembler();

    @Test
    void assemble_withClause_appendsClauseAfterBase() {
        // Given
        ClauseContent clause = new ClauseContent("anti-hallucination", "never fabricate", "en",
                InjectionTargets.SYSTEM_PROMPT, "hard", "1.0.0", List.of());
        TemplateContent template = new TemplateContent(BASE_TEXT, "not-applicable", List.of());
        // When
        String assembled = assembler.assemble(template, List.of(clause));
        // Then
        assertThat(assembled).startsWith(BASE_TEXT);
        assertThat(assembled).contains("never fabricate");
        assertThat(assembled).isEqualTo(BASE_TEXT + "\n\nnever fabricate\n");
    }

    @Test
    void assemble_noClauses_returnsBaseOnly() {
        // Given / When
        String assembled = assembler.assemble(new TemplateContent(BASE_TEXT, "not-applicable", List.of()),
                List.of());
        // Then
        assertThat(assembled).isEqualTo(BASE_TEXT + "\n");
    }

    @Test
    void assemble_wrongInjectionTarget_throwsDaAssetException() {
        // Given
        ClauseContent clause = new ClauseContent("compression-integrity", "text", "en",
                InjectionTargets.COMPRESSION_OUTPUT_RULES, "hard", "1.0.0", List.of());
        TemplateContent template = new TemplateContent(BASE_TEXT, "not-applicable", List.of());
        List<ClauseContent> clauses = List.of(clause);
        // When / Then
        assertThatThrownBy(() -> assembler.assemble(template, clauses))
                .isInstanceOf(DaAssetException.class).hasMessageContaining("injection-target mismatch");
    }

    @Test
    void assemble_realMigratedBaseAsset_containsKeyDASections() {
        // Given：真实迁移资产（DA GENERAL_AGENT 系统提示词 + 技能动态发现指引）
        String base = ResourceText.read("classpath:prompt-assets/system-prompt/base-system-prompt.md");
        TemplateContent template = new BaseSystemPromptTemplateSource(base).load();
        // When
        String assembled = assembler.assemble(template, List.of());
        // Then
        assertThat(assembled).contains("你是 DeepAnalyze").contains("零幻觉").contains("工作方法论")
                .contains("技能动态发现指引").contains("完成提醒");
    }

    @Test
    void assemble_datePlaceholder_injectedWithRunDate() {
        // Given：基础段落与条款均含日期占位符（特性 §3.4 动态日期注入）
        TemplateContent template = new TemplateContent(BASE_TEXT + " {{current_date}}", "not-applicable",
                List.of());
        ClauseContent clause = new ClauseContent("anti-hallucination-basic", "截至 {{current_date}}", "zh",
                InjectionTargets.SYSTEM_PROMPT, "hard", "1.0.0", List.of());
        // When
        String assembled = assembler.assemble(template, List.of(clause),
                java.time.LocalDate.of(2026, 9, 18));
        // Then：占位符全部替换为 ISO 日期，无残留
        assertThat(assembled).contains("2026-09-18").doesNotContain("{{current_date}}");
    }

    @Test
    void assemble_duplicateClauseText_sharedSegmentAppearsOnce() {
        // Given：两条文本完全相同的条款（共享段落场景，特性 §3.5 只出现一次）
        ClauseContent first = new ClauseContent("c1", "shared segment text", "zh",
                InjectionTargets.SYSTEM_PROMPT, "hard", "1.0.0", List.of());
        ClauseContent second = new ClauseContent("c2", "shared segment text", "zh",
                InjectionTargets.SYSTEM_PROMPT, "hard", "1.0.0", List.of());
        TemplateContent template = new TemplateContent(BASE_TEXT, "not-applicable", List.of());
        // When
        String assembled = assembler.assemble(template, List.of(first, second));
        // Then：成品只含一份
        assertThat(assembled.split("shared segment text", -1)).hasSize(2);
    }

    @Test
    void assemble_realAntiHallucinationBasicClause_dateInjected() {
        // Given：真实 basic 条款资产（含 {{current_date}} 占位符）
        String clauseText = ResourceText.read("classpath:prompt-assets/clauses/anti-hallucination-basic/clause.zh.md");
        assertThat(clauseText).contains("{{current_date}}");
        ClauseContent clause = new ClauseContent("anti-hallucination-basic", clauseText, "zh",
                InjectionTargets.SYSTEM_PROMPT, "hard", "1.0.0", List.of());
        TemplateContent template = new TemplateContent(BASE_TEXT, "not-applicable", List.of());
        // When
        String assembled = assembler.assemble(template, List.of(clause),
                java.time.LocalDate.of(2026, 9, 18));
        // Then：三处日期占位全部注入，在场性关键词在场
        assertThat(assembled).doesNotContain("{{current_date}}").contains("2026-09-18")
                .contains("零幻觉底线").contains("输出前自校验");
    }
}
