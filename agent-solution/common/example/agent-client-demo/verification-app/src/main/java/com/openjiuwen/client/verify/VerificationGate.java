/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.verify;

/**
 * 批次与手动调试互斥；保留原 Runtime 调试的多调用能力。
 *
 * @since 2026-07-27
 */
public final class VerificationGate {
    private boolean batch;
    private int debugRuns;

    /**
     * 尝试开始一个批次。已有批次或调试进行中时拒绝。
     *
     * @return 成功占用批次时返回 true
     */
    public synchronized boolean beginBatch() {
        if (batch || debugRuns > 0) {
            return false;
        }
        batch = true;
        return true;
    }

    /**
     * 结束当前批次并释放互斥。
     */
    public synchronized void endBatch() {
        batch = false;
    }

    /**
     * 尝试开始一次手动调试。批次进行中时拒绝。
     *
     * @return 成功进入调试时返回 true
     */
    public synchronized boolean beginDebug() {
        if (batch) {
            return false;
        }
        debugRuns++;
        return true;
    }

    /**
     * 结束一次手动调试。
     */
    public synchronized void endDebug() {
        debugRuns--;
    }
}
