/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.fork;

import com.openjiuwen.agents.reactrails.loopforest.observability.BranchedTrace;
import com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor;
import com.openjiuwen.agents.reactrails.loopforest.observability.LoopForestTrace;
import com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest;
import com.openjiuwen.agents.reactrails.loopforest.verification.ConvergenceEvaluator;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Fork 编排器——将 SubAgent 分叉结果登记到 {@link TraceForest}（graph 的执行引擎）。
 *
 * <p>组合套件内置分叉工具：fork_subtask 工具执行经过本类包装，
 * 但执行经过本类包装——子任务完成后自动在森林中创建 {@link BranchedTrace}。
 *
 * <p><b>最小 graph 闭环</b>（MVP）：
 * <ol>
 *   <li>宿主 agent 的 LLM 调用 fork_subtask(branchBrief)</li>
 *   <li>本类的 tracked executor 执行子任务（委托给实际 SubAgentExecutor）</li>
 *   <li>完成后在 TraceForest.addFork 创建分支（parentBranchId + forkPhaseIndex）</li>
 *   <li>结果返回给宿主——森林持有完整分支结构</li>
 * </ol>
 *
 * <p><b>Honest boundary</b>：
 * <ul>
 *   <li>MVP 的分支 trace 是结果投影（非子 agent 的真实 PevTrace）——当子 agent
 *       是 PEVAgent 时，未来应接 PevTraceSink 获取完整轨迹</li>
 *   <li>不做束宽管理/预算控制——fork 无限触发（由宿主的 BudgetRail 限制）</li>
 *   <li>不做收敛评估——ConvergenceRail 是独立组件（Step 4）</li>
 * </ul>
 *
 * @since 2026-08
 */
public final class ForkOrchestrator {
    private final TraceForest forest;

    /** 分支结果暂存：branchId → result（供 ConvergenceRail 消费）。 */
    private final Map<String, String> branchResults = new ConcurrentHashMap<>();

    /** 最近登记的分支（S3-P3 回滚行为的"当前分支"锚——ReAnchorRail 森林面写者用）。 */
    private volatile String lastBranchId;

    /** 根分支 ID（addRoot 时记账——R1-F6：替代两臂皆 null 的死守卫；
     * 只跟踪本 orchestrator 创建的根，森林全量根用 TraceForest.roots()）。 */
    private String rootBranchId;

    /**
     * 构造 ForkOrchestrator。
     *
     * @param forest 轨迹森林（由宿主创建并持有）
     */
    public ForkOrchestrator(TraceForest forest) {
        this.forest = forest;
    }

    /**
     * 创建一个追踪分叉的 SubAgentExecutor。
     *
     * <p>用法：
     * <pre>
     * ForkOrchestrator orch = new ForkOrchestrator(forest);
     * SubAgentExecutor exec = orch.forking(parentBranchId, forkPhase,
     *         (userInput, subGoal) -> actualExecution(userInput, subGoal));
     * // Register exec through GraphLoopRails.
     * </pre>
     *
     * @param parentBranchId 父分支 ID
     * @param forkPhaseIndex 父 trace 中的分叉点索引
     * @param delegate 实际执行逻辑
     * @return 包装后的 executor（执行后自动登记到森林）
     */
    public SubAgentExecutor forking(String parentBranchId, int forkPhaseIndex, SubAgentExecutor delegate) {
        return (userInput, subGoal) -> {
            String result = delegate.execute(userInput, subGoal);
            BranchedTrace branch = forest.addFork(parentBranchId, forkPhaseIndex, resultTrace(result, subGoal));
            // S3 P1 记账面（预注册 v1.1）：建分支即激活——状态转移/贡献由消费方显式标记
            forest.markBranch(branch.branchId(),
                    com.openjiuwen.agents.reactrails.loopforest.observability.BranchStatus.ACTIVE, null);
            this.lastBranchId = branch.branchId();
            // null 结果治理：branchResults 不收
            // null（CHM 拒绝）；调用方拿空串而非 null——组装路径的 Map.of("result", x)
            // 对 null 敌对（edpa SubAgentTool 实证 NPE），空串是模型可见的诚实信号；
            // trace 侧 INCONCLUSIVE 照记，resultOf 的"无结果"以缺席表达
            // 与 trace 谓词对齐（R8 lens3）：null 与 blank 同记 INCONCLUSIVE——
            // 候选集一致缺席（'无结果'单编码为缺席，消费方无双态分支）
            if (result != null && !result.isBlank()) {
                branchResults.put(branch.branchId(), result);
            }
            return result != null ? result : "";
        };
    }

    /**
     * 创建根分支的 tracked executor（从根分叉）。
     *
     * @param delegate 实际执行逻辑
     * @return 包装后的 executor
     */
    public SubAgentExecutor forkingFromRoot(SubAgentExecutor delegate) {
        // 惰性建根（闭包内 ensure）——装配期急切建根+
        // 闭包冻结 rootId 会被 RunLifecycleRail.beginRun 每任务清空，此后 fork 恒抛
        // parent branch not found（执行层数据面全死；测试因每次重取闭包未覆盖）。
        // 每次执行时按当前森林状态取/建根——beginRun 后首个 fork 自动重建。
        return (userInput, subGoal) -> {
            String rootId = ensureRoot();
            return forking(rootId, 0, delegate).execute(userInput, subGoal);
        };
    }

    /**
     * 取当前根；森林为空（beginRun 后/首执行）或记账失联时建根并记账。
     *
     * @return 根分支 ID
     */
    private synchronized String ensureRoot() {
        // synchronized：并行双 fork 同时空森林时防双根 race
        // （并发面：findRootId/addRoot 非原子）
        String rootId = findRootId();
        if (rootId == null || forest.get(rootId).isEmpty()) {
            rootId = forest.addRoot(resultTrace("root", "root")).branchId();
            this.rootBranchId = rootId;
            forest.markBranch(rootId, com.openjiuwen.agents.reactrails.loopforest.observability.BranchStatus.ACTIVE,
                    null);
        }
        return rootId;
    }

    /**
     * 获取指定分支的结果文本。
     *
     * @param branchId 分支 ID
     * @return 结果文本；无结果返回 null
     */
    public String resultOf(String branchId) {
        return branchResults.get(branchId);
    }

    /**
     * 获取全部分支结果（供 ConvergenceRail 消费）。
     *
     * @return 候选列表（branchId + result）
     */
    public List<ConvergenceEvaluator.Candidate> allResults() {
        // 按 branchId 排序——CHM 迭代序不定，平分时 bestOf 取首个会随哈希序漂移
        return branchResults.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(e -> new ConvergenceEvaluator.Candidate(e.getKey(), e.getValue())).collect(Collectors.toList());
    }

    /**
     * 跨任务隔离：新 run 开始——清空分支结果与根记账。
     *
     * <p>语义：task-A 的候选结果不进入 task-B 的收敛评估
     * （ConvergenceRail 经 BranchResultSupplier 读此处）；rootBranchId 必须同步
     * 置 null——否则 task-B 的 forkingFromRoot 拿 stale 根指向已被 forest.beginRun()
     * 清掉的分支，addFork 将抛 parent branch not found。
     */
    public void beginRun() {
        branchResults.clear();
        rootBranchId = null;
        lastBranchId = null;
    }

    /**
     * 最近登记的分支（S3-P3：回滚标记的"当前分支"锚；无任何分支为 null）。
     *
     * @return 最近分支 ID；空森林为 null
     */
    public String lastBranchId() {
        return lastBranchId != null ? lastBranchId : rootBranchId;
    }

    /**
     * 获取森林（供 ConvergenceRail 导航）。
     *
     * @return 关联的 TraceForest
     */
    public TraceForest forest() {
        return forest;
    }

    /**
     * 返回本 orchestrator 记账的根 ID。
     *
     * @return 记账的根分支 ID；null=尚未建根（首次调用时建）
     */
    private String findRootId() {
        return rootBranchId;
    }

    /**
     * 从子任务结果构造套件原生轨迹。
     *
     * @param result 子任务结果文本
     * @param subGoal 子任务目标
     * @return 最小轨迹
     */
    @SuppressWarnings("unused")
    private static LoopForestTrace resultTrace(String result, String subGoal) {
        return new LoopForestTrace(List.of(),
                result == null || result.isBlank()
                        ? LoopForestTrace.TerminalReason.INCONCLUSIVE
                        : LoopForestTrace.TerminalReason.PASSED,
                1);
    }
}