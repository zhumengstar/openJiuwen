/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

/**
 * 图纸不合规异常——装载与校验 fail-fast 的统一出口（不带病上线）。
 *
 * @since 2026-10
 */
public class BlueprintException extends RuntimeException {
    /**
     * 构造。
     *
     * @param message 不合规描述（含定位信息）
     */
    public BlueprintException(final String message) {
        super(message);
    }
}
