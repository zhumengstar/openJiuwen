/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

/**
 * One D3 list item: the registered agent identifier plus its embedded card
 * (FEAT-048 L2 §2.1).
 *
 * @param agentId the registered agent identifier
 * @param card the embedded card object
 * @since 0.1.0 (2026)
 */
public record AgentListItem(String agentId, CardObject card) {
    // 仅规范构造器，无额外成员。
}
