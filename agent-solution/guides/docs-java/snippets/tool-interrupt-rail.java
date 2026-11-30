/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.rail;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.harness.rails.interrupt.BaseInterruptRail;
import com.openjiuwen.harness.rails.interrupt.InterruptDecision;

import java.util.List;
import java.util.Map;

/**
 * 拦截指定高风险工具，approve/yes 放行，reject/no 拒绝；缺失或无法识别的回复继续等待。
 *
 * @since 2026-09-24
 */
public final class ConfirmToolExecutionRail extends BaseInterruptRail {
    public ConfirmToolExecutionRail() {
        super(List.of("write_file"));
    }

    /**
     * 首轮进入时挂起等待确认，续接轮消费用户决策放行或驳回。
     *
     * @param context     Agent 回调上下文
     * @param toolCall    即将执行的工具调用
     * @param resumeInput 续接输入（首轮为 null）
     * @return 中断决策：挂起 / 放行 / 驳回
     */
    @Override
    protected InterruptDecision resolveInterrupt(
            AgentCallbackContext context, ToolCall toolCall, Object resumeInput) {
        if (resumeInput instanceof String decision) {
            if ("approve".equalsIgnoreCase(decision) || "yes".equalsIgnoreCase(decision)) {
                return approve();
            }
            if ("reject".equalsIgnoreCase(decision) || "no".equalsIgnoreCase(decision)) {
                return reject(Map.of("cancelled", true, "reason", "user rejected tool execution"));
            }
        }
        String arguments = toolCall.getArguments() == null ? "" : toolCall.getArguments();
        InterruptRequest request = new InterruptRequest(
                "工具 " + toolCall.getName() + " 即将执行，请回复 approve/yes 或 reject/no", Map.of(), "");
        request.putExtraField("tool", toolCall.getName());
        request.putExtraField("arguments", arguments);
        return interrupt(request);
    }
}
