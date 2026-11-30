/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing.cardinality;

/**
 * 表示请求包含单个任务、多个任务或任务数量尚不明确。
 *
 * @since 0.1.0
 */
public enum TaskCardinality {
    SINGLE,
    MULTIPLE,
    UNKNOWN
}
