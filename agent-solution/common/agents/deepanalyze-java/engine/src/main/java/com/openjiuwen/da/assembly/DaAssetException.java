/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly;

/**
 * 装配层资产异常：元数据不全、模板副本缺失、占位符校验失败等装配期错误。
 *
 * <p>装配失败必须启动失败（fail-fast），不得降级为静默不带条款运行。</p>
 *
 * @since 0.1.1
 */
public class DaAssetException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * 构造装配异常。
     *
     * @param message 错误描述（须指明资产名与缺失/失败项）
     */
    public DaAssetException(String message) {
        super(message);
    }

    /**
     * 构造装配异常。
     *
     * @param message 错误描述（须指明资产名与缺失/失败项）
     * @param cause 原始异常
     */
    public DaAssetException(String message, Throwable cause) {
        super(message, cause);
    }
}
