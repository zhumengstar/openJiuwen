/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.sysprompt;

import com.openjiuwen.da.assembly.DaAssetException;
import com.openjiuwen.da.assembly.PromptTemplateSource;
import com.openjiuwen.da.assembly.TemplateContent;

import java.util.List;

/**
 * 系统提示词基础段落模板源：宿主自持，无 core 模板基底。
 *
 * @since 0.1.1
 */
public class BaseSystemPromptTemplateSource implements PromptTemplateSource {
    private static final String NOT_APPLICABLE = "not-applicable";

    private final String baseText;

    /**
     * 构造基础段落模板源。
     *
     * @param baseText 基础段落体系完整文本（含技能动态发现指引段落）
     */
    public BaseSystemPromptTemplateSource(String baseText) {
        this.baseText = baseText;
    }

    /**
     * 加载基础段落模板。
     *
     * @return 模板内容（baseCoreVersion 为 not-applicable，无 core 基底）
     */
    @Override
    public TemplateContent load() {
        if (baseText == null || baseText.isBlank()) {
            throw new DaAssetException("base system prompt asset missing or blank");
        }
        return new TemplateContent(baseText, NOT_APPLICABLE, List.of());
    }
}
