/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.concurrency.agent;

import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.harness.rails.interrupt.BaseInterruptRail;
import com.openjiuwen.harness.rails.interrupt.InterruptDecision;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Confirmation interrupt rail for the {@code confirm_action} Tool. Drives the
 * INPUT_REQUIRED task state so DFX-002 quota-release-on-interrupt and resume paths can be
 * exercised deterministically.
 *
 * @since 0.1.0
 */
public final class ConcurrencyInterruptRail {
    private static final Set<String> AFFIRMATIVE = Set.of("是", "确认", "同意", "继续", "yes", "y", "ok", "confirm");
    private static final Set<String> NEGATIVE = Set.of("否", "取消", "不同意", "no", "n", "cancel", "stop");

    private ConcurrencyInterruptRail() {
    }

    /**
     * Requires explicit user confirmation before allowing {@code confirm_action} to run.
     */
    public static final class ConfirmationRail extends BaseInterruptRail {
        public ConfirmationRail() {
            super(List.of(ConcurrencyTools.CONFIRM_ACTION));
        }

        @Override
        protected InterruptDecision resolveInterrupt(AgentCallbackContext context, ToolCall toolCall,
                Object resumeInput) {
            if (resumeInput == null) {
                return interrupt(InterruptRequest.builder().message("请确认执行该操作（回复：确认 / 取消）。")
                        .context(Map.of("_interrupt_kind", "confirm_action")).build());
            }
            String input = String.valueOf(resumeInput).trim();
            if (AFFIRMATIVE.contains(input.toLowerCase(Locale.ROOT))) {
                return approve();
            }
            if (NEGATIVE.contains(input.toLowerCase(Locale.ROOT))) {
                return reject(Map.of("status", "CANCELLED", "message", "用户已取消操作"));
            }
            return interrupt(InterruptRequest.builder().message("请明确回复确认或取消。")
                    .context(Map.of("_interrupt_kind", "confirm_action")).build());
        }
    }

    /**
     * Delegate (remote sub-agent) interrupt rail for the {@code delegate_subagent} Tool. Drives
     * INPUT_REQUIRED with {@code _interrupt_kind=subagent_wait} so the remote-sub-agent
     * quota-release/resume path (F-24) can be exercised deterministically.
     */
    public static final class DelegateRail extends BaseInterruptRail {
        public DelegateRail() {
            super(List.of(ConcurrencyTools.DELEGATE));
        }

        @Override
        protected InterruptDecision resolveInterrupt(AgentCallbackContext context, ToolCall toolCall,
                Object resumeInput) {
            if (resumeInput == null) {
                return interrupt(InterruptRequest.builder().message("等待远端子 Agent 返回（subagent_wait，本地模拟）……")
                        .context(Map.of("_interrupt_kind", "subagent_wait")).build());
            }
            // 模拟远端结果回传：任意续传输入均视为远端返回，恢复执行
            return approve();
        }
    }
}
