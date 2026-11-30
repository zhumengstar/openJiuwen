/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.internal;

import com.openjiuwen.client.api.ToolConfirmation;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 测试用确认对象。
 *
 * @since 2026-09-17
 */
final class Confirmations {
    private Confirmations() {
    }

    static ToolConfirmation sample(String toolCallId) {
        return withActions(toolCallId, List.of(ToolConfirmation.ConfirmAction.RESUME,
                ToolConfirmation.ConfirmAction.REJECT, ToolConfirmation.ConfirmAction.CANCEL));
    }

    static ToolConfirmation withActions(String toolCallId, List<ToolConfirmation.ConfirmAction> actions) {
        return new ToolConfirmation(toolCallId, "bash", "echo hi",
                List.of(new ToolConfirmation.RuleHit("bash", "tool", "tools.bash")), List.of(), "ask",
                ToolConfirmation.RiskLevel.MEDIUM, actions, Instant.now(), Optional.empty());
    }
}
