/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.singleagent.agents.ReActAgent;

import java.nio.file.Path;

/**
 * SmartResearch ↔ bench 工具桥：复用 bench 的 read/write/list/grep
 * 工具（含去重/归一/容错）。T1 first-wins 防线内置。
 *
 * @since 2026-09
 */
public final class SmartResearchBridge {
    private SmartResearchBridge() {
    }

    /**
     * 注册文件工具（含 first-wins 防线）。
     *
     * @param agent 宿主
     * @param work 工件根
     */
    public static void registerFileTools(final ReActAgent agent, final Path work) {
        clearGlobalTools();
        registerTool(agent, new ListDirTool(work));
        registerTool(agent, new ReadFileTool(work));
        registerTool(agent, new GrepTool(work));
        registerTool(agent, new WriteArtifactTool(work));
    }

    private static void clearGlobalTools() {
        // 全清（含 web_search/fork）——安全前提：Bridge 先于 suite install
        // 跑（顺序治本的完整形态见 smartresearch-alpha 模块
        // SmartResearchBridge.registerFileTools）。清旧 run 的全部
        // 工具，让后续 suite install 干净注册本 run 的。
        for (String id : new String[] {"write_artifact", "read_file",
                "list_dir", "grep", "web_search", "fork_subtask"}) {
            com.openjiuwen.core.runner.Runner.resourceMgr().removeTool(id, null,
                    com.openjiuwen.core.runner.base.TagMatchStrategy.ANY, true);
        }
    }

    private static void registerTool(final ReActAgent agent, final Tool tool) {
        agent.getAbilityManager().add(tool.getCard());
        var rm = com.openjiuwen.core.runner.Runner.resourceMgr();
        rm.removeTool(tool.getCard().getId(), null,
                com.openjiuwen.core.runner.base.TagMatchStrategy.ANY, true);
        rm.addTool(tool, agent.getCard().getId());
    }
}