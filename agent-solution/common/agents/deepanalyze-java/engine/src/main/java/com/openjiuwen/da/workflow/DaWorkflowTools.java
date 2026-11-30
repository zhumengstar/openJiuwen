/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.harness.deep_agent.DeepAgent;

/**
 * workflow_run 挂载支撑（smartresearch Bridge 注册先例形态）。
 *
 * <p>挂载以 {@code deepanalyze.workflow.enabled} 为门控：关闭时不注册，
 * core 流出面与未引入本特性时一致。工具实例无 per-Agent 可变状态
 * （runner 线程安全面在调度器：固定池 + 层 join），每 Agent 挂同一工具安全；
 * 进程级同名工具先清场再注册（Bridge 同款约束：并发多实例暂限一路）。</p>
 *
 * @since 0.1.3
 */
public final class DaWorkflowTools {
    private DaWorkflowTools() {
    }

    /**
     * 挂载六件套：workflow_run / delegate_task / task_output /
     * send_message / subagent_transcript / workflow_status
     * （单例初始化与 per-Task 工厂两处同款调用，调用方按 deepanalyze.workflow.enabled 决定是否挂载——
     * 消息区与审计森林取自执行器自持单例，两处挂载自动同源）。
     *
     * @param agent 目标 DeepAgent
     * @param runner 工作流执行器（消息区/审计森林的共享载体）
     * @param board 委托任务板（共享单例）
     * @param delegate delegate_task 的执行体（goal → 产物）
     * @param baseRoot 工作区基础根（workflow_run 各步输出落到其下的会话目录）
     */
    public static void attach(final DeepAgent agent, final DaWorkflowRunner runner, final DaTaskBoard board,
            final java.util.function.Function<String, String> delegate, final java.nio.file.Path baseRoot) {
        BaseAgent core = agent.getAgent();
        register(core, new WorkflowRunTool(runner, baseRoot));
        register(core, new DelegateTaskTool(board, delegate));
        register(core, new TaskOutputTool(board));
        register(core, runner.getSendMessage());
        register(core, new com.openjiuwen.agents.orchestration.SubagentTranscriptTool(runner.getTranscripts(),
                DaOrchestrationScope::currentKey, board::activityOf));
        register(core, new WorkflowStatusTool(board, runner.getTranscripts(), runner.getSendMessage()));
    }

    private static void register(final BaseAgent core, final Tool tool) {
        com.openjiuwen.da.tools.ToolMount.mount(core, tool);
    }
}
