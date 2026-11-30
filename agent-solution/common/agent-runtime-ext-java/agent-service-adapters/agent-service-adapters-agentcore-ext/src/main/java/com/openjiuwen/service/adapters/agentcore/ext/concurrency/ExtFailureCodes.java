/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.concurrency;

/**
 * ext 适配层对外契约失败码的唯一维护点（生产者侧单源）——消费方（如 DA engine 的
 * {@code DaErrorCodes}）引用本类常量，消除跨模块字面量双写（issue #473 判定链收尾）。
 * 更强单源（agent-service-spec 枚举）需跨仓改动，另行协作单承接。
 *
 * @since 0.1.3
 */
public final class ExtFailureCodes {
    /**
     * 会话槽位忙拒绝（ext 会话守卫经 AgentFailureDescriptor 透出的稳定失败码）。
     */
    public static final String CONVERSATION_BUSY = "CONVERSATION_BUSY";

    private ExtFailureCodes() {
    }
}
