/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import com.openjiuwen.core.singleagent.agents.ReActAgent;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 蓝图成员的 {@link ReActAgent} 绑定——"core 现成团队 Agent"的包装（1030 P0-1）。
 *
 * <p>成员收到的输入契约：subGoal = 成员 instruction + 上游产物投影
 * （见 {@link BlueprintScheduler}）；userInput（原始用户输入）非空时以
 * [user input] 段拼在 subGoal 之后——设计稿 §3.3「每步收 userInput + 上游
 * 产物投影」，两个位都不得丢弃。产物取 {@code invoke} 返回值的字符串形态。
 * 模型装配（LLM、rails、工具）完全归宿主——本类只做绑定，不做装配。</p>
 *
 * <p>null 结果治理（对齐 ForkOrchestrator 口径）：{@code invoke} 返回 null 时
 * 交付空串而非 null——「无结果」以空串/缺席表达，不双态。</p>
 *
 * <p>带成员活动记录执行时（{@link ActivityAwareExecutor}），用一次性会话 id 调用并经
 * {@link MemberActivityRail#observe} 绑定记录：成员需挂 {@link MemberActivityRail}
 * （{@link MemberAgentEquipment#equip} 已挂）才记得到工具调用。</p>
 *
 * @since 2026-10
 */
public final class ReActAgentMember implements ActivityAwareExecutor {
    private final ReActAgent agent;

    /**
     * 绑定成员。
     *
     * @param agent 已装配（LLM/rails/工具）的 ReActAgent
     */
    public ReActAgentMember(final ReActAgent agent) {
        this.agent = Objects.requireNonNull(agent, "agent");
    }

    /**
     * 成员实际收到的输入：subGoal，userInput 非空时以 [user input] 段拼在其后。
     *
     * @param userInput 原始用户输入
     * @param subGoal 成员目标（instruction + 上游产物 + 待读消息）
     * @return 成员输入全文
     */
    public static String memberInput(final String userInput, final String subGoal) {
        String goal = subGoal == null ? "" : subGoal;
        return userInput == null || userInput.isBlank() ? goal : goal + "\n\n[user input]\n" + userInput;
    }

    @Override
    public String execute(final String userInput, final String subGoal, final MemberActivity activity) {
        String input = memberInput(userInput, subGoal);
        String conversationId = "member-" + UUID.randomUUID();
        Object result = activity == null ? agent.invoke(input, null)
                : MemberActivityRail.observe(conversationId, activity,
                        () -> agent.invoke(Map.of("query", input, "conversation_id", conversationId), null));
        // ReActAgent.invoke 返回结果信封（Map，键含 output/result_type——rails 的
        // OUTPUT_KEY 惯例）：取 output 字段为产物文本；裸字符串形态照收（双态兼容）。
        // 整信封 String.valueOf 会把结构噪音（"output=...result_type=answer"）混进
        // 产物——真机 e2e 实测踩过（互审轮审计产物变信封回显）。
        if (result instanceof java.util.Map<?, ?> envelope && envelope.containsKey("output")) {
            Object output = envelope.get("output");
            return output == null ? "" : String.valueOf(output);
        }
        return result == null ? "" : String.valueOf(result);
    }
}
