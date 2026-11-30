/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.sysprompt;

import com.openjiuwen.da.assembly.ClauseContent;
import com.openjiuwen.da.assembly.DaAssetException;
import com.openjiuwen.da.assembly.InjectionTargets;
import com.openjiuwen.da.assembly.PromptAssembler;
import com.openjiuwen.da.assembly.TemplateContent;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 系统提示词装配器：基础段落体系（宿主自持，含技能动态发现指引段落）+ 已启用条款拼装整串。
 *
 * <p>不接线、不扩展 core 段落机制（SystemPromptBuilder / extraPromptSections 运行时实际不生效）。</p>
 *
 * <p>两条规格不变量（特性文档 §3.4/§3.5）：① 动态日期注入——成品中的
 * {@value #CURRENT_DATE_PLACEHOLDER} 占位符在装配时替换为运行当日日期
 * （ISO yyyy-MM-dd，对齐 DA 侧 toISOString 口径）；② 共享段落只出现一次——
 * 与基础段落或前序条款文本完全相同的条款不再重复追加。</p>
 *
 * @since 0.1.1
 */
public class DaSystemPromptAssembler implements PromptAssembler {
    /** 动态日期占位符（装配时注入运行当日日期）。 */
    public static final String CURRENT_DATE_PLACEHOLDER = "{{current_date}}";

    /**
     * 装配系统提示词成品（日期取运行当日）。
     *
     * @param template 基础段落模板内容
     * @param clauses 已启用条款（注入位置必须为 system-prompt）
     * @return 成品字符串
     */
    @Override
    public String assemble(TemplateContent template, List<ClauseContent> clauses) {
        return assemble(template, clauses, LocalDate.now());
    }

    /**
     * 装配系统提示词成品（显式日期，供测试与按运行日复放）。
     *
     * @param template 基础段落模板内容
     * @param clauses 已启用条款
     * @param currentDate 注入日期
     * @return 成品字符串
     */
    public String assemble(TemplateContent template, List<ClauseContent> clauses, LocalDate currentDate) {
        for (ClauseContent clause : clauses) {
            if (!InjectionTargets.SYSTEM_PROMPT.equals(clause.injectionTarget())) {
                throw new DaAssetException("clause injection-target mismatch clause=" + clause.name()
                        + " declared=" + clause.injectionTarget() + " expected=" + InjectionTargets.SYSTEM_PROMPT);
            }
        }
        StringBuilder builder = new StringBuilder(template.text().trim());
        for (ClauseContent clause : clauses) {
            String clauseText = clause.text().trim();
            if (clauseText.isEmpty() || builder.indexOf(clauseText) >= 0) {
                continue;
            }
            builder.append("\n\n").append(clauseText);
        }
        String isoDate = currentDate.format(DateTimeFormatter.ISO_LOCAL_DATE);
        return builder.append('\n').toString().replace(CURRENT_DATE_PLACEHOLDER, isoDate);
    }
}
