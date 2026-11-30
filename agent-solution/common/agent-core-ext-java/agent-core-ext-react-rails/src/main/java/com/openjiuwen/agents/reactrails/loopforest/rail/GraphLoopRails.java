/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.rail;

import com.openjiuwen.agents.reactrails.loopforest.execution.ForkTool;
import com.openjiuwen.agents.reactrails.loopforest.fork.ForkOrchestrator;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.TagMatchStrategy;
import com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest;
import com.openjiuwen.agents.reactrails.loopforest.verification.VetoRail;

import java.util.ArrayList;
import java.util.List;

/**
 * Graph-loop 装配门面——单一装配真源（registerOnto 范式）。
 *
 * <p>把 graph-loop 四层组装到宿主 agent（BaseAgent 任意形态——ReActAgent 直传、
 * DeepAgent 经 getAgent()）。挂载分工：本门面只挂 graph 句柄依赖的
 * rail（RunLifecycle/Veto/Convergence）；Budget/ReAnchor/ContextBudget/
 * Continuation 等单循环层可选能力由 LoopForestAgent.Builder 挂（裸宿主直挂
 * registerOnto 时这些能力需宿主自配——见 LoopForestAgent javadoc）：
 * <ol>
 *   <li><b>纪律层</b>：VetoRail（beforeToolCall 零提及写入拒绝）</li>
 *   <li><b>数据层</b>：TraceForest（树结构轨迹寻址）</li>
 *   <li><b>执行层</b>：fork_subtask 工具 + ForkOrchestrator（SubAgent 分叉→森林登记）</li>
 * </ol>
 *
 * <p><b>Honest boundary（MVP 边界）</b>：
 * <ul>
 *   <li>分支执行按<b>观测序串行</b>（host join 后逐个取结果）；单轮多 tool_calls 时
 *       agent-core 并行派发到共享池——真并发写者当前可达（TraceForest 逐操作 CHM 安全；
 *       BudgetRail 准入已原子化），复合查询的并发一致性仍 deferred</li>
 *   <li>无束宽管理——fork 触发由宿主 BudgetRail 限制束宽/总 fork 次数（token 维预留未接线）</li>
 *   <li>无回滚执行——TraceForest.pathToRoot 只提供寻址，重放属执行层（deferred）</li>
 *   <li>ConvergenceRail 的 BranchResultSupplier 桥接 ForkOrchestrator 的结果 Map——
 *       只包含已完成分支，不含在途分支</li>
 * </ul>
 *
 * <p><b>config-gated</b>：VetoRail 和 ConvergenceRail 均通过
 * {@code agent.registerRail} 挂载，host 可通过 config 切换启用/禁用。
 *
 * @since 2026-08
 */
public final class GraphLoopRails {
    private GraphLoopRails() {
    }

    /**
     * 装配 graph-loop 四层到宿主 agent（任意 {@link BaseAgent} 形态——泛化装配入口）。
     *
     * <p><b>宿主泛化</b>（2026-08-30 收敛 ReActAgent 绑定）：ReActAgent 直传即可；
     * DeepAgent 形态经 {@code deepAgent.getAgent()}（内层即 ReActAgent，example 层
     * edp-agent-integration-demo 的 Layer-2 定制同款路径）。所需宿主 API
     * （registerRail/getAbilityManager/getCard）全部在 BaseAgent 层。
     *
     * <p><b>Honest boundary（泛化前提）</b>：DeepAgent enableTaskLoop 下一次用户请求
     * = N 轮内层 invoke——本门面挂载的 RunLifecycleRail 按次清零会把 round k 的森林
     * 在 round k+1 清掉。run 身份键控（sessionId/round）属 LoopRunContext 演进范围
     * （见 RunLifecycleRail 边界注记），task-loop 宿主接入前须先落该层。
     *
     * <p><b>工具注册边界</b>：fork_subtask 以固定 id 注册进进程级全局
     * {@code Runner.resourceMgr()}。同 JVM 中重复注册该 id 会失败，避免宿主
     * 静默调用到其他实例的工具。多实例共用该 id 需要 agent-core 提供实例级
     * 或 session 级注册表。
     *
     * @param agent  宿主 agent（BaseAgent 任意形态）
     * @param config 装配配置（全参数显式，无默认值）
     * @return 装配结果（森林/编排器/各 rail 句柄）
     */
    public static RegistrationSummary registerOnto(BaseAgent agent, GraphLoopConfig config) {
        return registerOnto(agent, config, true);
    }

    /**
     * 装配 graph-loop，并允许宿主关闭内置 fork 工具。
     *
     * @param agent       宿主 agent
     * @param config      装配配置
     * @param forkEnabled 是否安装 fork_subtask
     * @return 装配结果；fork 关闭时 forkTool 为 null
     */
    public static RegistrationSummary registerOnto(BaseAgent agent, GraphLoopConfig config,
            boolean forkEnabled) {
        List<AgentRail> rails = new ArrayList<>();
        List<String> toolIds = new ArrayList<>();
        String owner = agent.getCard().getId();
        try {
            // ── 数据层 ──
            TraceForest forest = new TraceForest();

            // ── 执行层 ──
            ForkOrchestrator orchestrator = new ForkOrchestrator(forest);
            // 跨任务隔离：无条件挂载——forest/orchestrator 非 rail
            // 组件无钩子位，由本 rail 代管清零（rail 组件各自 beforeInvoke 自治清零）
            ForkTool forkTool = null;
            if (forkEnabled) {
                forkTool = new ForkTool(BudgetRail.FORK_TOOL_NAME, config.forkDescription(),
                        orchestrator.forkingFromRoot(config.subAgentExecutor()));
                registerTool(agent, forkTool);
                toolIds.add(forkTool.getCard().getId());
            }
            RunLifecycleRail lifecycle = new RunLifecycleRail(forest, orchestrator);
            agent.registerRail(lifecycle);
            rails.add(lifecycle);

            // ── 纪律层 ──
            // 契约非空即挂载（不硬编码工具名探针——任意写入工具契约均生效）
            VetoRail vetoRail = null;
            if (config.vetoContract() != null && !config.vetoContract().isEmpty()) {
                vetoRail = new VetoRail(config.vetoContract(), config.rejectionMessage());
                agent.registerRail(vetoRail);
                rails.add(vetoRail);
            }

            return new RegistrationSummary(agent, owner, forest, orchestrator, vetoRail, forkTool,
                    List.copyOf(rails), List.copyOf(toolIds));
        } catch (RuntimeException | Error failure) {
            for (int i = rails.size() - 1; i >= 0; i--) {
                agent.unregisterRail(rails.get(i));
            }
            for (String toolId : toolIds) {
                agent.getAbilityManager().remove(toolId);
                Runner.resourceMgr().removeTool(toolId, null, TagMatchStrategy.ALL, true);
            }
            throw failure;
        }
    }

    private static void registerTool(BaseAgent agent, Tool tool) {
        String id = tool.getCard().getId();
        if (agent.getAbilityManager().get(id).isPresent()) {
            throw new IllegalStateException("loop-forest tool already registered on host: " + id);
        }
        agent.getAbilityManager().add(tool.getCard());
        var result = Runner.resourceMgr().addTool(tool, null);
        if (result.isError()) {
            agent.getAbilityManager().remove(id);
            throw new IllegalStateException("loop-forest process-global tool registration failed: " + id,
                    Throwable.class.cast(result.getError()));
        }
    }

    /**
     * 装配结果——持有全部组件句柄（供断言/测试/运行时查询）。
     *
     * @param forest          轨迹森林
     * @param owner           宿主 card id，仅供调用方识别装配来源
     * @param orchestrator    fork 编排器
     * @param vetoRail        Veto rail（可能为 null——config 未配置时）
     * @param forkTool        fork 工具
     */
    public record RegistrationSummary(BaseAgent host, String owner, TraceForest forest,
            ForkOrchestrator orchestrator, VetoRail vetoRail, ForkTool forkTool,
            List<AgentRail> rails, List<String> toolIds) {

        /**
         * Removes all graph-loop side effects from the host and process registry.
         */
        public void uninstall() {
            for (int i = rails.size() - 1; i >= 0; i--) {
                host.unregisterRail(rails.get(i));
            }
            for (String toolId : toolIds) {
                host.getAbilityManager().remove(toolId);
                Runner.resourceMgr().removeTool(toolId, null, TagMatchStrategy.ALL, true);
            }
        }
    }
}