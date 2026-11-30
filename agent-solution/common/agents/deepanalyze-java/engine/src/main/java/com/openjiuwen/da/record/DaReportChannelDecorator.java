/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.record;

import com.openjiuwen.da.ownstore.DaReportRepo;
import com.openjiuwen.da.tools.DaSessionWorkspace;
import com.openjiuwen.da.tools.env.SessionOutputChannel;

/**
 * 报告落库装饰支撑（FEAT-069 §3.4）——两装配点（DaEngineConfiguration/
 * DaAgentFactory）共用的通道装饰器工厂；会话/租户按推送时解析（请求携带
 * 值优先——#446 池线程可靠来源，空回落 DaSessionWorkspace/任务上下文；
 * 单例通道服务多会话）。
 *
 * @since 0.1.4
 */
public final class DaReportChannelDecorator {
    private DaReportChannelDecorator() {
    }

    /**
     * 构造装饰器（数据面缺席时返回恒等——不装饰）。
     *
     * @param reportRepo 报告仓储（null 则恒等）
     * @param writer 记录写者（null 则恒等）
     * @param reportsEnabled 报告写机制开关
     * @return 通道装饰器
     */
    public static java.util.function.UnaryOperator<SessionOutputChannel> of(
            final DaReportRepo reportRepo, final DaExecutionRecordWriter writer,
            final boolean reportsEnabled) {
        if (reportRepo == null || writer == null || !reportsEnabled) {
            return channel -> channel;
        }
        return channel -> new DaReportRecordingChannel(channel, reportRepo, writer,
                () -> DaSessionWorkspace.currentSessionId().orElse("unknown-session"),
                com.openjiuwen.da.toolcontext.DaTenantResolver::currentTenant);
    }
}
