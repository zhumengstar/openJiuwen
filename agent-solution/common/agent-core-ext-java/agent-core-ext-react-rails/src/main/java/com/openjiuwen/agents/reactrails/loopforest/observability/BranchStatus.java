/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.observability;

/**
 * 分支生命周期状态（签名节点五态的产品面子集）。
 *
 * <p>状态转移由写者显式标记（{@link TraceForest#markBranch}）：
 * <ul>
 *   <li>{@link #ACTIVE}——建分支即激活（ForkOrchestrator 建分支时标）</li>
 *   <li>{@link #CONVERGED}——被收敛评估选中（ConvergenceRail 消费面，P2）</li>
 *   <li>{@link #PRUNED}——被剪枝（未被选中/预算淘汰）</li>
 *   <li>{@link #DEADEND}——死胡同（指纹命中——归因进 pruneReason）</li>
 *   <li>{@link #ROLLED_BACK}——回滚弃置（回滚执行后标，P3）</li>
 * </ul>
 *
 * @since 2026-08
 */
public enum BranchStatus {
    /** 活跃（可回滚到此——rollbackTarget 的候选态）。 */
    ACTIVE,
    /** 收敛选中（终态）。 */
    CONVERGED,
    /** 剪枝（终态）。 */
    PRUNED,
    /** 死胡同（终态——deadends() 查询源）。 */
    DEADEND,
    /** 回滚弃置（终态——非回滚目标）。 */
    ROLLED_BACK
}