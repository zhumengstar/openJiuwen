/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.TagMatchStrategy;
import com.openjiuwen.core.singleagent.BaseAgent;

/**
 * 内嵌工具上架助手——core 注册链统一落点（先清后挂，进程级同名清场）。
 *
 * <p>与 kb / workflow 两族的注册形态同款：{@code abilityManager.add(card)}
 * ＋ {@code resourceMgr} 先清后挂。集中一处供聚合入口与各族装配面共用，
 * 避免注册次序细节分叉。</p>
 *
 * @since 0.1.3
 */
public final class ToolMount {
    private ToolMount() {
    }

    /**
     * 上架单件工具（同名先清场再挂载）。
     *
     * @param core 目标 core agent
     * @param tool 待上架工具
     */
    public static void mount(final BaseAgent core, final Tool tool) {
        core.getAbilityManager().add(tool.getCard());
        Runner.resourceMgr().removeTool(tool.getCard().getId(), null, TagMatchStrategy.ANY, true);
        Runner.resourceMgr().addTool(tool, core.getCard().getId());
    }
}
