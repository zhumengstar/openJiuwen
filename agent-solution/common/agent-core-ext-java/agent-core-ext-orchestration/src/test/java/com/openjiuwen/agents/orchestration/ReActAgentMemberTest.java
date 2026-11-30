/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.core.session.AgentSessionApi;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * ReActAgentMember 输入契约测试——userInput 非空时以 [user input] 段拼入成员输入。
 *
 * <p>回归背景：原实现丢弃 userInput 位（成员只收到 subGoal），与设计稿 §3.3
 * 「每步收 userInput + 上游产物投影」不符；修复后两个位都进入成员输入。</p>
 */
class ReActAgentMemberTest {
    @Test
    void userInputAppendedAsUserInputSection() {
        ProbeAgent probe = new ProbeAgent();
        ReActAgentMember member = new ReActAgentMember(probe);

        String out = member.execute("原始问题", "检索证据\n\n[upstream outputs]\nX");

        assertThat(out).isEqualTo("R");
        assertThat(probe.seen).hasSize(1);
        assertThat(String.valueOf(probe.seen.get(0)))
                .contains("检索证据").contains("[user input]").contains("原始问题");
    }

    @Test
    void blankUserInputKeepsSubGoalOnly() {
        ProbeAgent probe = new ProbeAgent();
        ReActAgentMember member = new ReActAgentMember(probe);

        String out = member.execute("", "审校");

        assertThat(out).isEqualTo("R");
        assertThat(String.valueOf(probe.seen.get(0))).isEqualTo("审校");
    }

    /**
     * 探针代理：记录 invoke 收到的输入，返回固定结果信封。
     */
    private static final class ProbeAgent extends ReActAgent {
        private final List<Object> seen = new ArrayList<>();

        /**
         * 构造探针。
         */
        ProbeAgent() {
            super(AgentCard.builder().name("probe").build());
        }

        /**
         * 记录输入并返回固定信封。
         *
         * @param input 输入
         * @param session 会话（未用）
         * @return 固定结果信封
         */
        @Override
        public Object invoke(final Object input, final AgentSessionApi session) {
            seen.add(input);
            return Map.of("output", "R");
        }
    }
}
