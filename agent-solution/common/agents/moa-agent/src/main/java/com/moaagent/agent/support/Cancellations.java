/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.support;

import java.util.concurrent.CancellationException;

/**
 * 将中断转换为取消异常，向调用方传播取消信号。
 *
 * @since 0.1.0
 */
public final class Cancellations {
    private Cancellations() { }

    /**
     * 以取消异常承载中断，保留原始中断作为原因。
     *
     * @param action 被取消的动作
     * @param cause 中断异常
     * @return 待抛出的取消异常
     */
    public static CancellationException propagate(String action, InterruptedException cause) {
        CancellationException cancellation = new CancellationException(action);
        cancellation.initCause(cause);
        return cancellation;
    }
}
