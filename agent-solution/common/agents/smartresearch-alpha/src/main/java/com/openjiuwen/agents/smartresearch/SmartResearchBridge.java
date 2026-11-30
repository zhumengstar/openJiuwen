/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch;

import com.openjiuwen.agents.smartresearch.tools.FileToolFactory;
import com.openjiuwen.agents.smartresearch.tools.WriteFileTool;
import com.openjiuwen.agents.smartresearch.tools.ReadFileTool;
import com.openjiuwen.agents.smartresearch.tools.ListDirTool;
import com.openjiuwen.agents.smartresearch.tools.GrepTool;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.harness.tools.FilesystemTool;

import java.nio.file.Path;

/**
 * SmartResearch 文件工具桥：注册 read/write/list/grep 四件套
 * （{@link FilesystemTool} + {@code FileToolFactory}，含去重/归一/容错）。
 * first-wins 防线内置。
 *
 * @since 2026-09
 */
public final class SmartResearchBridge {
    /**
     * 写工具的 ToolCard id——本模块内写门（ResearchCitationVeto / CitationFormatGuard）、
     * 纠错文案与全局清场都只认这一个名字。真源是 {@code WriteFileTool} 的 card id；
     * 单测锁定两者相等，防止工具换名而门不跟（曾因 write_artifact → write_file 换名
     * 导致两道写门在生产装配里从未触发）。
     */
    public static final String WRITE_TOOL_ID = "write_file";

    /** 读文件工具 id（真源 {@code ReadFileTool} card id，单测锁定相等）。 */
    public static final String READ_TOOL_ID = "read_file";

    /** 列目录工具 id（真源 {@code ListDirTool} card id，单测锁定相等）。 */
    public static final String LIST_TOOL_ID = "list_dir";

    /** 文本检索工具 id（真源 {@code GrepTool} card id，单测锁定相等）。 */
    public static final String GREP_TOOL_ID = "grep";

    /** 检索工具 id（真源 {@code WikipediaSearchTool.TOOL_NAME}；归档 rail 与能力面裁剪都认它）。 */
    public static final String SEARCH_TOOL_ID = com.openjiuwen.agents.smartresearch.tools.WikipediaSearchTool.TOOL_NAME;

    /** suite 内建 fork 工具 id（定义在 react-rails，本模块只在清场时引用）。 */
    static final String FORK_TOOL_ID = "fork_subtask";

    /** 全局清场时移除的全部工具 id（本模块注册的 + suite 可能注册的）。 */
    static final String[] ALL_TOOL_IDS = {WRITE_TOOL_ID, READ_TOOL_ID, LIST_TOOL_ID, GREP_TOOL_ID,
            SEARCH_TOOL_ID, FORK_TOOL_ID};

    private SmartResearchBridge() {
    }

    /**
     * 注册文件工具（使用 agent-core-ext-react-rails 的 Tool Adapters）。
     *
     * @param agent 宿主
     * @param work 工件根
     */
    public static void registerFileTools(final ReActAgent agent, final Path work) {
        clearGlobalTools();
        FilesystemTool fsTool = new FilesystemTool(work.toString());
        registerTool(agent, new ListDirTool(fsTool, work.toString()));
        registerTool(agent, new ReadFileTool(fsTool, work.toString()));
        registerTool(agent, new GrepTool(fsTool, work.toString()));
        // Note: WriteFileTool 替代原有的 WriteArtifactTool，功能更通用
        registerTool(agent, new WriteFileTool(fsTool, work.toString()));
    }

    // 包私有：SmartResearch.teardown() 复用（实例生命周期——装配前清场与
    // 实例收尾共用同一清空逻辑；AbilityManager 侧随 fresh-agent-per-phase 丢弃，无需清）。
    static void clearGlobalTools() {
        // 全清（含 web_search/fork）——安全前提：Bridge 先于 suite install
        // 跑（SmartResearch.buildRoleAgent 的顺序治本）。清旧 run 的全部
        // 工具，让后续 suite install 干净注册本 run 的。
        //
        // ⚠️ 边界：本方法动的是**进程级**
        // ResourceMgr，而它按角色 agent 逐个调用 → 全局派发绑定归**最后**
        // 注册的那个 agent。当前安全，理由是两条并存：① 同一 SmartResearch
        // 的三个角色 agent **共用同一个 work 路径**，绑谁等价；② 各实例
        // **顺序**装配（前一个跑完才建下一个）。**若将来并发/常驻多实例**
        // （并行测试、多会话托管），后建实例会摘掉前建实例的文件工具——
        // 届时须改成按实例隔离（如绑定带实例前缀的 tool id）。
        for (String id : ALL_TOOL_IDS) {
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