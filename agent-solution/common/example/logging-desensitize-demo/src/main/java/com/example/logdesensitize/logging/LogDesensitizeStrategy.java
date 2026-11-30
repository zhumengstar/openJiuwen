/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.example.logdesensitize.logging;

/**
 * 日志脱敏 SPI 接口。
 *
 * <p>对已格式化的完整日志行进行脱敏处理。用户实现本接口并注册为 Spring Bean，
 * 即可替换默认的 {@link CustomerLogDesensitizeStrategy}。
 *
 * @since 2026-09-18
 */
public interface LogDesensitizeStrategy {
    /**
     * 对已格式化的完整日志行进行脱敏处理。
     *
     * @param formattedLine 原始日志行（含时间戳、级别、消息等完整格式）
     * @return 脱敏后的日志行
     */
    String desensitize(String formattedLine);
}
