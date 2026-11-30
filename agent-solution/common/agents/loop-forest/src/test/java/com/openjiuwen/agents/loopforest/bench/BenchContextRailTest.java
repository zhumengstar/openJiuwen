/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * BenchContextRail 离线承重——摘要通道/成对逐出/去重（不发 LLM）。
 *
 * @since 2026-08
 */
class BenchContextRailTest {
    private static AgentCallbackContext ctx(com.openjiuwen.core.singleagent.rail.EventInputs inputs,
            Map<String, Object> extra) {
        return AgentCallbackContext.builder()
                .agent(new Object()).inputs(inputs).extra(extra).build();
    }

    @Test
    void readToolResultFeedsDigestAndPinAppears() {
        V2BenchE2eTest.BenchContextRail rail = new V2BenchE2eTest.BenchContextRail("SYS", "INJ");
        // ① read_file 工具结果 → afterToolCall 更新摘要
        ToolCallInputs ti = new ToolCallInputs();
        ti.setToolName("read_file");
        ti.setToolArgs(Map.of("path", "arm_a5/registry.json"));
        ti.setToolResult(Map.of("path", "arm_a5/registry.json",
                        "text", "# station table\nst-01 primary daily", "truncated", false));
        rail.afterToolCall(ctx(ti, new HashMap<>()));

        // ② 下一轮模型调用 → 摘要钉进消息
        ModelCallInputs mi = ModelCallInputs.builder()
                .messages(new ArrayList<>(List.of(
                        new UserMessage("TASK"))))
                .build();
        rail.beforeModelCall(ctx(mi, new HashMap<>()));
        java.util.List<Object> msgs = mi.getMessages();
        String injected = msgs.stream()
                .map(m -> String.valueOf(m instanceof
                        com.openjiuwen.core.foundation.llm.schema.BaseMessage bm
                        ? bm.getContent() : m))
                .filter(s -> s.startsWith("[File digests]"))
                .findFirst().orElse("");
        assertThat(injected).as("read 后下一轮必须出现摘要钉").isNotBlank();
        assertThat(String.valueOf(injected)).contains("arm_a5/registry.json").contains("st-01");
    }

    @Test
    void digestPinReplacesNotAccumulates() {
        V2BenchE2eTest.BenchContextRail rail = new V2BenchE2eTest.BenchContextRail("SYS", "INJ");
        ToolCallInputs ti = new ToolCallInputs();
        ti.setToolName("read_file");
        ti.setToolArgs(Map.of("path", "a.csv"));
        ti.setToolResult(Map.of("path", "a.csv", "text", "content-a", "truncated", false));
        rail.afterToolCall(ctx(ti, new HashMap<>()));
        ModelCallInputs mi1 = ModelCallInputs.builder()
                .messages(new ArrayList<>(List.of(
                        new UserMessage("T"))))
                .build();
        rail.beforeModelCall(ctx(mi1, new HashMap<>()));
        // 第二轮：同样的消息序列（含旧钉）→ 应替换不累积
        ModelCallInputs mi2 = ModelCallInputs.builder()
                .messages(new ArrayList<>(mi1.getMessages()))
                .build();
        rail.beforeModelCall(ctx(mi2, new HashMap<>()));
        java.util.List<Object> msgs2 = mi2.getMessages();
        long pins = msgs2.stream()
                .map(m -> String.valueOf(m instanceof
                        com.openjiuwen.core.foundation.llm.schema.BaseMessage bm
                        ? bm.getContent() : m))
                .filter(s -> s.startsWith("[File digests]")).count();
        assertThat(pins).as("摘要钉恰好一块（替换不累积）").isEqualTo(1);
    }

@Test
    void midCourseTextRoundTriggersContinuationSteering() {
        // 续跑语义单一真源化：行为已迁 main 的 ContinuationRail（bench rail 仅留 probe）
        com.openjiuwen.agents.reactrails.loopforest.reanchor.ContinuationRail rail =
                new com.openjiuwen.agents.reactrails.loopforest.reanchor.ContinuationRail("out/v2a5.json");
        List<String> pushed = new java.util.ArrayList<>();
        java.util.Queue<String> queue =
                new java.util.concurrent.ConcurrentLinkedQueue<String>() {
                    @Override
                    public boolean offer(String message) {
                        pushed.add(message);
                return super.offer(message);
                    }
                };
        var am = new com.openjiuwen.core.foundation.llm.schema.AssistantMessage();
        am.setContent("I'll examine the data files to gather station info.");
        ModelCallInputs mi = new ModelCallInputs();
        mi.setMessages(new ArrayList<>(List.of(
                        new UserMessage("q"))));
        mi.setResponse(am);
        AgentCallbackContext ctx = AgentCallbackContext.builder()
                .agent(new Object()).inputs(mi).build();
        ctx.bindSteeringQueue(queue);
        rail.afterModelCall(ctx);
        org.assertj.core.api.Assertions.assertThat(pushed)
                .as("中途文本轮（无 tool_calls 无 DONE）触发续跑 steering")
                .hasSize(1);
        org.assertj.core.api.Assertions.assertThat(pushed.get(0))
                .contains("Continue:").contains("out/v2a5.json").contains("DONE");
        org.assertj.core.api.Assertions.assertThat(rail.continuations()).isEqualTo(1);
        // DONE 标记轮不续跑
        var done = new com.openjiuwen.core.foundation.llm.schema.AssistantMessage();
        done.setContent("All fields written. DONE");
        ModelCallInputs miDone = new ModelCallInputs();
        miDone.setMessages(new ArrayList<>(List.of(
                        new UserMessage("q"))));
        miDone.setResponse(done);
        AgentCallbackContext ctxDone = AgentCallbackContext.builder()
                .agent(new Object()).inputs(miDone).build();
        ctxDone.bindSteeringQueue(queue);
        rail.afterModelCall(ctxDone);
        org.assertj.core.api.Assertions.assertThat(pushed)
                .as("含 DONE 标记的真终答不再续跑").hasSize(1);
    }

    /**
     * 超窗逐出承重（终态 4-lens MAJOR-8）：26 组不同 path 的 assistant(toolCall)+tool
     * 超 MAX_TOOL_MSGS=24 → while 逐出循环必须把 ToolMessage 数压回 ≤24，且首条
     * user 消息（逐出禁区 i>=2）保留、最旧组（f0）被清。驱动面=beforeModelCall
     * 公开回调（变更写回 inputs.setMessages——断言对象是写回后的列表）。
     */
    @Test
    void overCapDistinctPathsEvictToBoundedWindow() {
        V2BenchE2eTest.BenchContextRail rail = new V2BenchE2eTest.BenchContextRail("SYS", "INJ");
        java.util.List<Object> msgs = new java.util.ArrayList<>();
        msgs.add(new com.openjiuwen.core.foundation.llm.schema.UserMessage("start"));
        for (int i = 0; i < 26; i++) {
            com.openjiuwen.core.foundation.llm.schema.AssistantMessage am =
                    new com.openjiuwen.core.foundation.llm.schema.AssistantMessage();
            am.setToolCalls(java.util.List.of(
                    com.openjiuwen.core.foundation.llm.schema.ToolCall.builder().build()));
            msgs.add(am);
            com.openjiuwen.core.foundation.llm.schema.ToolMessage tm =
                    new com.openjiuwen.core.foundation.llm.schema.ToolMessage();
            tm.setContent(java.util.Map.of("path", "arm_a5/f" + i + ".json", "text", "c" + i));
            msgs.add(tm);
        }
        com.openjiuwen.core.singleagent.rail.ModelCallInputs in = ModelCallInputs.builder().messages(msgs).build();
        rail.beforeModelCall(ctx(in, new java.util.HashMap<>()));
        java.util.List<Object> out = in.getMessages();
        long toolMsgs = out.stream().filter(m -> m instanceof
                com.openjiuwen.core.foundation.llm.schema.ToolMessage).count();
        assertThat(toolMsgs).as("超窗后 ToolMessage 数必须 ≤ MAX_TOOL_MSGS=24（逐出生效）")
                .isLessThanOrEqualTo(24);
        // 只查 ToolMessage 载体："[File digests]" 钉块按设计保留被逐文件路径文本
        // （逐出≠失忆——留知识不留窗口占用），不能作为逐出失败的证据
        boolean f0ToolGone = out.stream()
                .noneMatch(m -> m instanceof com.openjiuwen.core.foundation.llm.schema.ToolMessage tm
                        && String.valueOf(tm.getContent()).contains("arm_a5/f0.json"));
        assertThat(f0ToolGone).as("最旧交换组（f0）的 ToolMessage 必须被逐出").isTrue();
        boolean startKept = out.stream().anyMatch(m -> m instanceof
                com.openjiuwen.core.foundation.llm.schema.UserMessage um
                && "start".equals(String.valueOf(um.getContent())));
        assertThat(startKept).as("首条 user 消息（逐出禁区）保留").isTrue();
    }

    /**
     * 防自旋守卫承重（终态 4-lens R3 m10）：逐出失效（无可逐出的 assistant-工具组但
     * 超窗）必须快速 fail-loud——连续两轮零删除即抛，而非 while 无限自旋挂死。
     */
    @Test
    void stuckEvictionFailsLoudInsteadOfSpinning() {
        V2BenchE2eTest.BenchContextRail rail = new V2BenchE2eTest.BenchContextRail("SYS", "INJ");
        java.util.List<Object> msgs = new java.util.ArrayList<>();
        msgs.add(new com.openjiuwen.core.foundation.llm.schema.UserMessage("start"));
        // 26 条裸 ToolMessage（无 assistant-工具组）——toolMsgCount 超 24 但逐出无锚点
        for (int i = 0; i < 26; i++) {
            com.openjiuwen.core.foundation.llm.schema.ToolMessage tm =
                    new com.openjiuwen.core.foundation.llm.schema.ToolMessage();
            tm.setContent(java.util.Map.of("path", "arm_a5/x" + i + ".json", "text", "c" + i));
            msgs.add(tm);
        }
        com.openjiuwen.core.singleagent.rail.ModelCallInputs in = ModelCallInputs.builder().messages(msgs).build();
        assertThatThrownBy(() -> rail.beforeModelCall(ctx(in, new java.util.HashMap<>())))
                .as("逐出连续零删除必须快速抛出（防自旋守卫）")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("evictOldestToolExchange");
    }
    /**
     * 同 path 去重承重（终态 4-lens MAJOR-8）：同文件重复读取只存最新一条
     * （dedupSamePathReads——Python latest-read-wins 同构）。
     */
}