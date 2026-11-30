/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.reanchor;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * ContinuationRail 续跑语义的运行时验证（S2X-SUSPECT-02 治本伴随测试）。
 *
 * <p>背景：agent-core 0.1.14.post1 主循环对无 tool_calls 响应直接 answer 退出
 * （字节码 offset 1153-1195 无 pending 检查），ContinuationRail push 的续跑
 * steering 成为孤儿——S2-X qf-off-12k r2 的 7 轮早亡实证（过渡语被误判终答）。
 * 0.1.15 主循环新增 bare→hasPendingSteering→续跑分支 + String-invoke 队列
 * auto-provision（issue#13）。本测试锁定该行为：FakeModel 第 1 次调用返回
 * bare 过渡语，断言主循环以续跑 steering 消息发起第 2 次调用而非终止。
 *
 * <p>零外部依赖（FakeModel 不触网）——无 env-gate，属常跑单测。
 */
class ContinuationRailRuntimeTest {
    /**
     * 脚本化假模型：第 1 次返回 bare 过渡语（无 tool_calls），之后返回带
     * DONE 标记的终答——复刻 qf-off-12k r2 的早亡形态后给出正常收尾。
     * 每次调用记录 messages 参数（续跑 steering 注入的直接证据源）。
     *
     * @param messages 消息参数
     * @return 返回值
     */
    private static final class FakeModel extends Model {
        private int calls;

        private final List<String> invocations = new ArrayList<>();

        FakeModel() {
            super(ModelClientConfig.builder().clientId("cont-runtime-test").clientProvider("OpenAI").apiKey("fake")
                    .apiBase("fake").build(), ModelRequestConfig.builder().modelName("fake-model").build());
        }

        /**
         * 消息内容快照：BaseMessage 的 toString 不展开 content——逐消息
         * 拼 getContent 才能作为 steering 注入的文本证据源。
         *
         * @param messages 消息参数
         * @return 模型响应
         */
        private static String snapshot(Object messages) {
            StringBuilder sb = new StringBuilder();
            if (messages instanceof Iterable<?> it) {
                for (Object m : it) {
                    sb.append(String.valueOf(m));
                    if (m instanceof com.openjiuwen.core.foundation.llm.schema.BaseMessage bm) {
                        sb.append(' ').append(String.valueOf(bm.getContent()));
                    }
                    sb.append('\n');
                }
            } else {
                sb.append(String.valueOf(messages));
            }
            return sb.toString();
        }

        @Override
        public CompletionStage<AssistantMessage> invoke(List<BaseMessage> messages, ModelInvokeOptions options) {
            calls++;
            invocations.add(snapshot(messages));
            if (calls == 1) {
                return CompletableFuture.completedFuture(AssistantMessage.builder()
                        .content("Now let me read all candidate files to extract dates.")
                        .build());
            }
            return CompletableFuture.completedFuture(AssistantMessage.builder().content("Task complete. DONE").build());
        }

        @Override
        public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages, ModelInvokeOptions options) {
            return List.<AssistantMessageChunk>of().iterator();
        }
    }

    /**
     * bare 过渡语轮必须以续跑 steering 消息续跑而非误判终答
     * （0.1.14.post1 必红、0.1.15 绿——mutation-RED 双向验证过）。
     */
    @Test
    @SuppressWarnings("unchecked")
    void bareTransitionRoundContinuesInsteadOfTerminating() {
        ReActAgent agent = new ReActAgent(AgentCard.builder().name("cont-runtime-test").build());
        if (agent.getConfig() instanceof ReActAgentConfig cfg) {
            cfg.configureMaxIterations(10);
        }
        FakeModel fake = new FakeModel();
        agent.setLlm(fake);
        ContinuationRail rail = new ContinuationRail("out/test.json");
        agent.registerRail(rail);

        Object result = agent.invoke("Do a task", null);

        assertThat(fake.calls).as("bare 过渡语后主循环须续跑（第 2 次调用发生）而非 answer 退出").isGreaterThanOrEqualTo(2);
        assertThat(String.valueOf(fake.invocations.get(1))).as("第 2 次调用的消息须含 ContinuationRail 注入的续跑 steering（直接证据）")
                .contains("Continue: keep using");
        assertThat(rail.continuations()).as("ContinuationRail 须检测到 bare 轮并 push 续跑 steering").isGreaterThanOrEqualTo(1);
        Map<String, Object> resultMap = (Map<String, Object>) result;
        assertThat(resultMap.get("result_type")).as("终态须为 answer（DONE 终答）").isEqualTo("answer");
        assertThat(String.valueOf(resultMap.get("output"))).as("终答内容须含完成标记 DONE").contains("DONE");
    }
}