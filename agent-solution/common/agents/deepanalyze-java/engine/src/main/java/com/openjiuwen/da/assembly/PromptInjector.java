/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly;

import com.openjiuwen.da.config.DaAgentBuildContext;

/**
 * 注入器：成品字符串 → core 公开配置面。
 *
 * <p>压缩线把成品交给 DaCompressionPromptRail（写入其 DialogueCompressorConfig.customCompressionPrompt）；
 * 系统线写入 DeepAgentConfig.Builder.systemPrompt。均不得要求 core 新增 API。</p>
 *
 * <p>opt-in 铁律：任一装配线开关关闭时，注入器不得被调用，
 * 宿主不得向 core 传入任何与未引入本特性时不同的提示词文本。</p>
 *
 * @since 0.1.1
 */
public interface PromptInjector {
    /**
     * 把装配成品注入宿主构建期上下文。
     *
     * @param assembledPrompt 装配成品字符串
     * @param context 宿主构建期上下文（携带 DeepAgentConfig.Builder 与 rails 列表）
     */
    void inject(String assembledPrompt, DaAgentBuildContext context);
}
