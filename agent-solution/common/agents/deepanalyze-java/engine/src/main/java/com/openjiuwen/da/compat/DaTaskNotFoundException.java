/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

/**
 * 任务/资源未命中：映射为 404（DA 同源 {error} 错误体）。
 *
 * <p>重连与属主校验失败走通用消息（"Task not found or buffer expired"，
 * 不区分"不存在"与"无权访问"，不泄露任务是否存在）；控制面端点按 DA 同源
 * 语义给出各自消息（如 "Task not found or not running"、"Session not found"），
 * 均不含内部细节。</p>
 *
 * @since 0.1.1
 */
public class DaTaskNotFoundException extends RuntimeException {
    /**
     * 构造异常（消息回写给调用方，不得携带 taskId 以外的内部标识）。
     *
     * @param message DA 同源错误文本
     */
    public DaTaskNotFoundException(String message) {
        super(message);
    }
}
