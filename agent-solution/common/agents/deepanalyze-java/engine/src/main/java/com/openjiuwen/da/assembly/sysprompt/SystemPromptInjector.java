/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.sysprompt;

import com.openjiuwen.da.assembly.PromptInjector;
import com.openjiuwen.da.config.DaAgentBuildContext;

/**
 * 系统提示词注入器：成品整串写入 DeepAgentConfig.Builder.systemPrompt。
 *
 * @since 0.1.1
 */
public class SystemPromptInjector implements PromptInjector {
    /**
     * 把成品系统提示词写入构建期上下文的 DeepAgentConfig 构建器。
     *
     * @param assembledPrompt 装配成品（基础段落 + 已启用条款）
     * @param context 宿主构建期上下文
     */
    @Override
    public void inject(String assembledPrompt, DaAgentBuildContext context) {
        context.getConfigBuilder().systemPrompt(assembledPrompt);
    }
}
