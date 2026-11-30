/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.compression;

import com.openjiuwen.da.assembly.PromptInjector;
import com.openjiuwen.da.config.DaAgentBuildContext;

/**
 * 压缩提示词注入器：成品交给 DaCompressionPromptRail 并登记到构建期上下文。
 *
 * <p>开关开启时装配 DaCompressionPromptRail（不装配 core 原生 preset rail，避免双份压缩处理器）；
 * 开关关闭时本注入器不被调用，宿主装配 core 原生 ContextProcessorRail（preset），逐字节回落默认模板。</p>
 *
 * @since 0.1.1
 */
public class CompressionPromptInjector implements PromptInjector {
    private final boolean enableReload;

    /**
     * 构造注入器（reload 关闭）。
     */
    public CompressionPromptInjector() {
        this(false);
    }

    /**
     * 构造注入器。
     *
     * @param enableReload 压缩取回开关（透传宿主 Rail：工具注册与提示引用同源）
     */
    public CompressionPromptInjector(boolean enableReload) {
        this.enableReload = enableReload;
    }

    /**
     * 把成品压缩提示词经宿主 Rail 注入构建期上下文。
     *
     * @param assembledPrompt 装配成品（core 默认模板完整文本 + 条款）
     * @param context 宿主构建期上下文
     */
    @Override
    public void inject(String assembledPrompt, DaAgentBuildContext context) {
        context.addRail(new DaCompressionPromptRail(assembledPrompt, enableReload));
    }
}
