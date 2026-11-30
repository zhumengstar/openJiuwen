/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

/**
 * 任务执行池饱和拒绝：映射为 503 {error}（评审整改：有界池 AbortPolicy 的对外形态）。
 *
 * @since 0.1.1
 */
public class DaServerBusyException extends RuntimeException {
    /**
     * 构造异常。
     *
     * @param message 错误描述（回写给调用方）
     */
    public DaServerBusyException(String message) {
        super(message);
    }
}
