/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import com.openjiuwen.da.toolcontext.DaToolContext;
import com.openjiuwen.da.toolcontext.DaToolContextHolder;

/**
 * 编排运行态的会话归属：委托任务板、消息收件箱、运行轨迹都按 DA 会话分区，
 * 一个会话看不到、也投递不到另一个会话的任务、消息与轨迹。
 *
 * <p>归属键取当前工具调用的 DA 会话（{@link DaToolContextHolder}：本线程上下文，取不到时
 * 用 core 在工具线程上绑定的会话）。取不到会话（单测、宿主直调）时归入共用分区
 * {@link #UNSCOPED}。调度器在自己的线程池里回调消息消费面，那里取不到会话——
 * 调用方须在工具线程上先取键再传下去。</p>
 *
 * @since 0.1.3
 */
final class DaOrchestrationScope {
    /** 无会话上下文时的共用分区键。 */
    static final String UNSCOPED = "";

    private DaOrchestrationScope() {
    }

    /**
     * 当前工具调用所属会话的分区键。
     *
     * @return 会话 id；无会话上下文时为 {@link #UNSCOPED}
     */
    static String currentKey() {
        return DaToolContextHolder.get().map(DaToolContext::sessionId)
                .filter(sessionId -> !sessionId.isBlank()).orElse(UNSCOPED);
    }
}
