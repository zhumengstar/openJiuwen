/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.sysprompt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.da.assembly.DaAssetException;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import java.time.LocalDate;
import java.util.List;

/**
 * SubagentPromptCatalog 单测：真实资产四角色拼装、同源段落、日期注入、
 * 在场性判定与元数据校验（特性 §3.5）。
 *
 * @since 0.1.1
 */
class SubagentPromptCatalogTest {
    private static final LocalDate RUN_DATE = LocalDate.of(2026, 9, 18);

    private final SubagentPromptCatalog catalog = new SubagentPromptCatalog(new DefaultResourceLoader());

    @Test
    void roles_fourSubagentDefinitionsListed() {
        // Given / When / Then：子 Agent 定义族齐备（特性 §3.5）
        assertThat(catalog.roles()).containsExactly("explore", "compile", "verify", "coordinator");
    }

    @Test
    void assemble_explore_roleTextAndSharedSegmentsPresent() {
        // Given / When
        String prompt = catalog.assemble("explore", RUN_DATE);
        // Then：角色段落与共享段落（basic 反幻觉/语言规则/输出格式/工具能力参考）在场
        assertThat(prompt).contains("检索探索助手").contains("检索原则").contains("报告格式")
                .contains("语言规则").contains("零幻觉底线").contains("输出格式规范").contains("工具能力参考");
        // Then：日期占位已注入、插槽已消费
        assertThat(prompt).contains("2026-09-18").doesNotContain("{{current_date}}")
                .doesNotContain("{{shared_segments}}");
    }

    @Test
    void assemble_eachTier_matchesDeclaredMapping() {
        // Given / When：四角色按 §3.4 档位映射（compile→standard、verify→strict、explore/coordinator→basic）
        String explore = catalog.assemble("explore", RUN_DATE);
        String compile = catalog.assemble("compile", RUN_DATE);
        String verify = catalog.assemble("verify", RUN_DATE);
        String coordinator = catalog.assemble("coordinator", RUN_DATE);
        // Then：档位文本特征在场（standard 增补来源标注、strict 增补禁止心算）
        assertThat(explore).contains("零幻觉底线").doesNotContain("禁止心算");
        assertThat(compile).contains("[来源: 工具名/文件名]").doesNotContain("禁止心算");
        assertThat(verify).contains("禁止心算");
        assertThat(coordinator).contains("零幻觉底线").doesNotContain("禁止心算");
    }

    @Test
    void assemble_sharedSegments_appearExactlyOnce() {
        // Given / When
        String prompt = catalog.assemble("verify", RUN_DATE);
        // Then：共享段落单份出现（同源一致 + 只出现一次）
        assertThat(prompt.split("## 语言规则", -1)).hasSize(2);
        assertThat(prompt.split("## 输出格式规范", -1)).hasSize(2);
        assertThat(prompt.split("## 工具能力参考", -1)).hasSize(2);
    }

    @Test
    void assemble_compile_includesFinishReminder() {
        // Given / When
        String prompt = catalog.assemble("compile", RUN_DATE);
        // Then：compile 角色声明完成提醒段落（不再要求调用不存在的 finish 工具）
        assertThat(prompt).contains("完成提醒").contains("直接在回答里给出最终结论").doesNotContain("finish");
    }

    @Test
    void assemble_compile_finishReminderCarriesPreCompletionChecklist() {
        // Given / When
        String prompt = catalog.assemble("compile", RUN_DATE);
        // Then：原版 finish 工具描述里的完成前自检（幻觉检查、产出完整性等）改由完成提醒段落承载
        assertThat(prompt).contains("结束前先自检").contains("幻觉检查").contains("产出完整性").contains("答案清晰");
    }

    @Test
    void assemble_allRolesAndBasePrompt_mentionNoRemovedOrReplacedTool() {
        // 已删除（google_translate、youtube_transcript、两个 mcp 别名）与已由 openJiuwen 能力替换
        // （think、finish、context_expand、tool_discover、agent_todo）的工具名不得出现在任何提示词里
        List<String> prompts = new java.util.ArrayList<>();
        for (String role : catalog.roles()) {
            prompts.add(catalog.assemble(role, RUN_DATE));
        }
        prompts.add(com.openjiuwen.da.assembly.asset.ResourceText.read(
                "classpath:prompt-assets/system-prompt/base-system-prompt.md"));
        java.util.regex.Pattern removed = java.util.regex.Pattern.compile("\\b(google_translate|youtube_transcript"
                + "|mcp__vlm__analyze_image|mcp__websearch__search|think|finish|context_expand|tool_discover"
                + "|agent_todo)\\b");
        for (String prompt : prompts) {
            assertThat(removed.matcher(prompt).results().map(java.util.regex.MatchResult::group).toList()).isEmpty();
        }
    }

    @Test
    void assemble_coordinator_containsOrchestrationDiscipline() {
        // Given / When
        String prompt = catalog.assemble("coordinator", RUN_DATE);
        // Then：依赖图/并行串行/结果综合/失败恢复在场（§3.5 委托编排纪律）
        assertThat(prompt).contains("协调调度助手").contains("依赖图构建").contains("子任务描述规范")
                .contains("失败恢复策略").doesNotContain("工具能力参考");
    }

    @Test
    void assemble_unknownRole_throwsDaAssetException() {
        // Given / When / Then
        assertThatThrownBy(() -> catalog.assemble("no-such-role", RUN_DATE))
                .isInstanceOf(DaAssetException.class).hasMessageContaining("unknown subagent role");
    }

    @Test
    void assemble_sectionOrder_followsDeclaredSharedSegmentsOrder() {
        // Given / When
        String prompt = catalog.assemble("explore", RUN_DATE);
        // Then：段落秩序 = language-rule → anti-hallucination → output-format → tool-guidance
        int languageIndex = prompt.indexOf("## 语言规则");
        int antiIndex = prompt.indexOf("## 信息准确性规则");
        int outputIndex = prompt.indexOf("## 输出格式规范");
        int guidanceIndex = prompt.indexOf("## 工具能力参考");
        assertThat(languageIndex).isLessThan(antiIndex);
        assertThat(antiIndex).isLessThan(outputIndex);
        assertThat(outputIndex).isLessThan(guidanceIndex);
    }
}
