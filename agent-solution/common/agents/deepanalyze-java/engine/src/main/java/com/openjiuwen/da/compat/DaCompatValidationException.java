/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

/**
 * DA 兼容端点入参校验失败：映射为 400（DA 同源 {error} 错误体）。
 *
 * @since 0.1.1
 */
public class DaCompatValidationException extends RuntimeException {
    /**
     * 构造校验异常。
     *
     * @param message 错误描述（回写给调用方）
     */
    public DaCompatValidationException(String message) {
        super(message);
    }
}
