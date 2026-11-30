/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

/**
 * stub 工具的可注入失败序列——契约测试的「注错器」。
 *
 * <p>parity 判据要可证伪：三分计数与分族药方只有在<b>真失败发生时</b>才算被
 * 验证。本类让测试按剧本注入失败（队列为空 = 全成功），每次 invoke 消费一档；
 * 失败族 {@link StubFailureFamily} 与
 * {@link com.openjiuwen.agents.reactrails.toolkit.ToolTelemetry} 的三分一一对应。</p>
 *
 * @since 0.1.3
 */
public final class DaStubFailures {
    private final Deque<StubFailureFamily> pending;

    private DaStubFailures(final List<StubFailureFamily> families) {
        this.pending = new ArrayDeque<>(families);
    }

    /**
     * 构造失败序列（按消费顺序排列）。
     *
     * @param families 失败族序列（空 = 不注入，全部成功）
     * @return 注错器
     */
    public static DaStubFailures of(final StubFailureFamily... families) {
        return new DaStubFailures(List.of(families));
    }

    /**
     * 消费下一档失败（无待注入失败返回 null——成功路径）。
     *
     * @return 失败族；序列耗尽时为 null
     */
    public StubFailureFamily next() {
        return pending.poll();
    }
}
