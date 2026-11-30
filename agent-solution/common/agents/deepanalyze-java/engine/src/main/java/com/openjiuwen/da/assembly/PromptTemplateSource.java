/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly;

/**
 * 模板源：产出模板完整文本及其元数据（版本钉死）。
 *
 * @since 0.1.1
 */
public interface PromptTemplateSource {
    /**
     * 加载模板内容与元数据。
     *
     * @return 模板内容；加载失败（副本缺失、元数据不全）抛 {@link DaAssetException}
     */
    TemplateContent load();
}
