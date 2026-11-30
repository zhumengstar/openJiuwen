/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly;

import java.util.List;

/**
 * 装配器：模板文本 + 条款 → 成品字符串。
 *
 * <p>不变量：不得改写模板任何既有章节文本；条款落点必须在元数据声明的注入位置。</p>
 *
 * @since 0.1.1
 */
public interface PromptAssembler {
    /**
     * 装配成品提示词。
     *
     * @param template 模板内容
     * @param clauses 已启用条款（可为空列表）
     * @return 成品字符串
     * @throws DaAssetException 条款注入位置与装配线不符、占位符校验失败等时抛出
     */
    String assemble(TemplateContent template, List<ClauseContent> clauses);
}
