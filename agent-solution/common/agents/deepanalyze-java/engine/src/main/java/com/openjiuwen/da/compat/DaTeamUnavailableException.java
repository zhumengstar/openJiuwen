/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

/**
 * 团队通道缺席（FEAT-069 §6.4：teamId 携带而数据面未启用——503 不回落）。
 *
 * @since 0.1.4
 */
public class DaTeamUnavailableException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * 构造（固定消息）。
     */
    public DaTeamUnavailableException() {
        super("data plane unavailable");
    }
}
