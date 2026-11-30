/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

/**
 * 共享 PG 数据面未配置：映射为 503（技能读面/provider 探测等强依赖数据面的端点）。
 *
 * @since 0.1.1
 */
public class DaDataPlaneUnavailableException extends RuntimeException {
    /**
     * 构造异常。
     *
     * @param message 错误描述（回写给调用方）
     */
    public DaDataPlaneUnavailableException(String message) {
        super(message);
    }
}
