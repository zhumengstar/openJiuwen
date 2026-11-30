/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

/**
 * 可注入的失败族——与
 * {@link com.openjiuwen.agents.reactrails.toolkit.ToolTelemetry} 的三分一一对应。
 *
 * <p>先例形态：BranchStatus 独立枚举文件（react-rails 已过闸）。</p>
 *
 * @since 0.1.3
 */
public enum StubFailureFamily {
    /** 请求畸形被拒（4xx 族）。 */
    MALFORMED,
    /** 网络层/瞬态失败。 */
    TRANSPORT,
    /** 限流重试耗尽。 */
    RATE_LIMIT
}
