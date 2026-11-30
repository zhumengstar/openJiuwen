/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

/**
 * 委托任务状态（DaTaskBoard 生命周期）。
 *
 * @since 0.1.3
 */
public enum TaskStatus {
    /** 执行中。 */
    RUNNING,
    /** 已完成。 */
    COMPLETED,
    /** 已失败。 */
    FAILED
}
