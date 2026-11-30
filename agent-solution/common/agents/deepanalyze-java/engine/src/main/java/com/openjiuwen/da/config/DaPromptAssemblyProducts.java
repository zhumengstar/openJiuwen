/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import com.openjiuwen.da.assembly.PromptAssemblyLine;

import java.util.Optional;

/**
 * 提示词装配产物：两条装配线的成品与装配线句柄（构建 DeepAgentConfig 时经注入器消费）。
 *
 * @param compressionPrompt 压缩提示词成品（开关关闭时为空）
 * @param systemPrompt 系统提示词成品（开关关闭时为空）
 * @param compressionLine 压缩装配线（注入器通道）
 * @param systemPromptLine 系统提示词装配线（注入器通道）
 * @since 0.1.1
 */
public record DaPromptAssemblyProducts(Optional<String> compressionPrompt, Optional<String> systemPrompt,
        PromptAssemblyLine compressionLine, PromptAssemblyLine systemPromptLine) {
}
