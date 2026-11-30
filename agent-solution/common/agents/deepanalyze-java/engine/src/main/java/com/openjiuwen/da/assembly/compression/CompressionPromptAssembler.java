/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.compression;

import com.openjiuwen.da.assembly.ClauseContent;
import com.openjiuwen.da.assembly.DaAssetException;
import com.openjiuwen.da.assembly.InjectionTargets;
import com.openjiuwen.da.assembly.PromptAssembler;
import com.openjiuwen.da.assembly.TemplateContent;

import java.util.List;

/**
 * 压缩提示词装配器：core 默认模板完整文本 + OUTPUT RULES 指令区落点注入条款。
 *
 * <p>不变量：</p>
 * <ul>
 *     <li>模板既有章节文本零改写（只在 OUTPUT RULES 区末尾追加条款文本）；</li>
 *     <li>条款注入位置声明必须为 compression.output-rules；</li>
 *     <li>成品必须保留 {compression_target_tokens} 占位符
 *         （缺失时 core 占位符替换静默跳过，装配期必须 fail-fast）。</li>
 * </ul>
 *
 * @since 0.1.1
 */
public class CompressionPromptAssembler implements PromptAssembler {
    /**
     * core 占位符：压缩目标 token 数（DialogueCompressor 运行期替换）。
     */
    public static final String TARGET_TOKENS_PLACEHOLDER = "{compression_target_tokens}";

    private static final String OUTPUT_RULES_HEADING = "## OUTPUT RULES";
    private static final String NEXT_SECTION_MARKER = "\n## ";

    /**
     * 装配压缩提示词成品。
     *
     * @param template 受控副本模板内容
     * @param clauses 已启用条款（注入位置必须为 compression.output-rules）
     * @return 成品字符串
     */
    @Override
    public String assemble(TemplateContent template, List<ClauseContent> clauses) {
        String templateText = template.text();
        if (!templateText.contains(TARGET_TOKENS_PLACEHOLDER)) {
            throw new DaAssetException("compression template placeholder missing placeholder="
                    + TARGET_TOKENS_PLACEHOLDER + " baseCoreVersion=" + template.baseCoreVersion());
        }
        int headingIndex = templateText.indexOf(OUTPUT_RULES_HEADING);
        if (headingIndex < 0) {
            throw new DaAssetException("compression template section missing section=" + OUTPUT_RULES_HEADING
                    + " baseCoreVersion=" + template.baseCoreVersion());
        }
        for (ClauseContent clause : clauses) {
            if (!InjectionTargets.COMPRESSION_OUTPUT_RULES.equals(clause.injectionTarget())) {
                throw new DaAssetException("clause injection-target mismatch clause=" + clause.name()
                        + " declared=" + clause.injectionTarget() + " expected="
                        + InjectionTargets.COMPRESSION_OUTPUT_RULES);
            }
        }
        if (clauses.isEmpty()) {
            return templateText;
        }
        String insertion = buildInsertion(clauses);
        int nextSection = templateText.indexOf(NEXT_SECTION_MARKER, headingIndex + OUTPUT_RULES_HEADING.length());
        if (nextSection < 0) {
            return templateText + insertion;
        }
        return templateText.substring(0, nextSection) + insertion + templateText.substring(nextSection);
    }

    private static String buildInsertion(List<ClauseContent> clauses) {
        StringBuilder builder = new StringBuilder();
        for (ClauseContent clause : clauses) {
            builder.append('\n').append(clause.text().trim()).append('\n');
        }
        return builder.toString();
    }
}
