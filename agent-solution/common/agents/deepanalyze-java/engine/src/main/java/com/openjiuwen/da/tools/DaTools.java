/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.da.tools.env.DaToolEnv;
import com.openjiuwen.da.tools.file.DaFileTools;
import com.openjiuwen.da.tools.file.DaWriteGrepTools;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 通道④内嵌工具的聚合注册入口（《DA工具交付约定》§1/§3——签名按规约冻结）。
 *
 * <p><b>所有权边界</b>：本类的工具实现是<b>工具团队交付物</b>（每工具一个
 * final 类，经构造器直接装配，落本包）；宿主侧交付的是 {@link DaToolEnv}
 * 契约与注入装配（§2.6 冻结责任方=宿主）。聚合入口按环境依赖装载工具：
 * workspaceRoot 在场时提供 grep、sleep、structured_output，输出通道在场时
 * 提供推送三件；sysOperation 在场时再提供文件、bash、notebook 和
 * tool_create 工具。</p>
 *
 * <p>MCP/OpenAPI 和技能体系工具经各自宿主装配面接入；环境字段缺席的工具不上架。</p>
 *
 * @since 0.1.3
 */
public final class DaTools {
    private DaTools() {
    }

    /**
     * 聚合返回全部通道④内嵌工具。
     *
     * @param env 环境依赖（宿主注入；工具的 build 形参从中取）
     * @return 工具列表（可直接放入 DeepAgentConfig.tools）
     */
    public static List<Tool> all(final DaToolEnv env) {
        List<Tool> tools = new ArrayList<>();
        Path root = env.workspaceRoot();
        if (root != null) {
            tools.add(new DaWriteGrepTools.GrepTool(root.toString(), env.sysOperation()));
            tools.add(new DaBuiltinTools.SleepTool());
            tools.add(new DaStructuredOutputTool());
            if (env.outputChannel() != null) {
                tools.addAll(DaPushTools.all(env.outputChannel()));
            }
            if (env.sysOperation() != null) {
                tools.add(new DaFileTools.GlobTool(env.sysOperation(), root));
                tools.add(new DaBuiltinTools.ListFilesTool(env.sysOperation(), root));
                tools.add(new DaFileTools.EditFileTool(env.sysOperation(), root));
                tools.add(new DaFileTools.ReadFilePagedTool(env.sysOperation(), root));
                tools.add(new DaWriteGrepTools.WriteFileTool(env.sysOperation(), root.toString()));
                tools.add(new DaWriteGrepTools.NotebookReadTool(env.sysOperation(), root));
                tools.add(new DaBuiltinTools.BashCommandTool(env.sysOperation(), root.toString()));
                tools.add(new DaToolCreateTool.ToolCreateTool(env.sysOperation(), root));
            }
        }
        return List.copyOf(tools);
    }
}
