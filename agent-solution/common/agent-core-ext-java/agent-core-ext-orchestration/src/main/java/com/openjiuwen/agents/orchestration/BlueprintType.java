/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

/**
 * 图纸类型——1030 P0-1 的四种施工图。
 *
 * <p>{@code cross_validation}（P0-2 第五图纸）是<b>输入形态</b>而非运行形态：
 * 装载器把 perspectives/review/auditor 声明<b>编译成 DAG</b>（视角层并行、
 * 互审层依赖边、审计员汇点）——调度器零专用分支，全复用 DAG 机制。
 * 编译产物 {@code type() == DAG}。</p>
 *
 * @since 2026-10
 */
public enum BlueprintType {
    /** 流水线：一个接一个（steps 有序串联，上游产物自动传递）。 */
    PIPELINE,
    /** 依赖图：谁的前置就绪就拉起谁（depends_on 声明边，层内并行）。 */
    DAG,
    /** 全并行：一起跑（members 全员同层）。 */
    PARALLEL,
    /** 单兵：直跑（恰好一个成员）。 */
    SINGLE
}
