/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly;

import java.util.List;

/**
 * 条款源：按启用开关产出已启用条款。
 *
 * <p>不变量：开关关闭的条款不得进入装配输入；元数据不全的资产加载即失败。</p>
 *
 * @since 0.1.1
 */
public interface PromptClauseSource {
    /**
     * 加载已启用条款。
     *
     * @return 已启用条款列表（可为空列表，不返回 null）
     * @throws DaAssetException 资产缺失或元数据不全时抛出
     */
    List<ClauseContent> loadEnabled();
}
