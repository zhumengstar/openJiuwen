/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly;

import java.util.List;

/**
 * 条款内容：已启用条款的装配输入。
 *
 * @param name 条款名（条款目录名）
 * @param text 条款文本（按装配线语言习惯选定的变体）
 * @param language 文本语言变体标识（如 en / zh）
 * @param injectionTarget 注入位置声明（compression.output-rules / system-prompt）
 * @param strength 指令强度分级（hard / advisory）
 * @param assetVersion 资产版本标识（回溯键）
 * @param presenceMarkers 在场性判定关键词清单（装配期校验成品包含全部声明项）
 * @since 0.1.1
 */
public record ClauseContent(String name, String text, String language, String injectionTarget, String strength,
        String assetVersion, List<String> presenceMarkers) {
}
