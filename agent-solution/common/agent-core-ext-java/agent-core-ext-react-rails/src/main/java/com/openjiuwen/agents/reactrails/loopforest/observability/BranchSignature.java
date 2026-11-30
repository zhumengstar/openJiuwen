/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.observability;

import java.util.List;

/**
 * 森林节点签名——分支的世界状态指纹与贡献记账（S3 签名节点的数据结构）。
 *
 * <p>记忆的结构化升级（S2 判定表"记忆是主约束"的森林面落地）：消息面墓碑（转净即蒸发）
 * 升级为节点级持久记录——分支贡献了什么、为何被淘汰、回滚锚定什么世界状态。
 *
 * <p><b>不可变值对象</b>：状态转移=整体替换（TraceForest 旁路 Map 持有——不动
 * BranchedTrace 的拓扑不可变语义，与 childrenIndex 同为运营态旁路）。
 *
 * @param worldFingerprint 分支局部世界状态指纹（草稿/中间产物内容指纹——非全局工件；
 *                          诚实注记：生产写点当前恒传空串——真实指纹的
 *                          写者属实验装配的 branch-local draft 预留面）
 * @param status 分支生命周期状态
 * @param pruneReason 淘汰/回滚原因（归因：死胡同指纹命中 / 契约回归 / 预算）
 * @param contributions 该分支产出的已验证字段/证据（块 4.7 BranchOutcome 的第一列；
 *                       诚实注记：recordContribution 生产消费方属实验装配
 *                       预留——当前仅测试调用，非死代码而是预注册 D2 臂的预留面）
 * @since 2026-08
 */
public record BranchSignature(String worldFingerprint, BranchStatus status, String pruneReason,
        List<String> contributions) {

    /**
     * 构造签名（防御拷贝）。
     *
     * @param worldFingerprint 世界指纹
     * @param status 状态
     * @param pruneReason 归因（可为 null）
     * @param contributions 贡献清单
     */
    public BranchSignature {
        contributions = contributions == null ? List.of() : List.copyOf(contributions);
    }

    /**
     * 派生：状态转移（保留指纹与贡献）。
     *
     * @param newStatus 新状态
     * @param reason 归因（可为 null）
     * @return 新签名
     */
    public BranchSignature withStatus(BranchStatus newStatus, String reason) {
        return new BranchSignature(worldFingerprint, newStatus, reason, contributions);
    }

    /**
     * 派生：追加贡献（保留状态）。
     *
     * @param contribution 贡献条目
     * @return 新签名
     */
    public BranchSignature withContribution(String contribution) {
        var next = new java.util.ArrayList<>(contributions);
        next.add(contribution);
        return new BranchSignature(worldFingerprint, status, pruneReason, next);
    }

    /**
     * 便捷视图：贡献计数（择优/审计消费）。
     *
     * @return 贡献条数
     */
    public int contributionCount() {
        return contributions.size();
    }

    /** 空指纹常量（建分支时世界状态未知）。 */
    public static final String UNKNOWN_FINGERPRINT = "";
}