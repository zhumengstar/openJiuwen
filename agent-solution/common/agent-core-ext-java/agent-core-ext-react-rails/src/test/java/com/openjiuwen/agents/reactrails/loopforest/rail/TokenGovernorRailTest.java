/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.rail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * TokenGovernorRail v1.3 承重锁定：纯实测信号驱动 / 计数政策逐出 /
 * 配对保真 / keepRecent 豁免 / 级联升级 A→B。
 */
class TokenGovernorRailTest {
    private static AgentCallbackContext ctxWith(List<Object> msgs) {
        ModelCallInputs inputs = ModelCallInputs.builder().messages(msgs).build();
        return AgentCallbackContext.builder().inputs(inputs).build();
    }

    /**
     * rail 改写的是 inputs（setMessages）——断言必须读回 inputs 的列表。
     *
     * @param ctx 回调上下文
     * @return inputs 持有的消息列表（rail 改写后的真值）
     */
    @SuppressWarnings("unchecked")
    private static List<Object> sent(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ModelCallInputs inputs)) {
            throw new IllegalStateException("expected ModelCallInputs");
        }
        return (List<Object>) inputs.getMessages();
    }

    /**
     * 注入真实 usage 反馈（v1.3 触发信号）并跑 afterModelCall。
     *
     * @param ctx         回调上下文
     * @param inputTokens 模拟的 API inputTokens
     * @return 同一 ctx（response 已注入）
     */
    private static AgentCallbackContext report(AgentCallbackContext ctx, int inputTokens) {
        AssistantMessage am = new AssistantMessage("r");
        com.openjiuwen.core.foundation.llm.schema.UsageMetadata u =
                new com.openjiuwen.core.foundation.llm.schema.UsageMetadata();
        u.setInputTokens(inputTokens);
        am.setUsageMetadata(u);
        if (!(ctx.getInputs() instanceof ModelCallInputs inputs)) {
            throw new IllegalStateException("expected ModelCallInputs");
        }
        inputs.setResponse(am);
        return ctx;
    }

    /**
     * 构造交换组：assistant(N tool_calls) + N tool 结果（各 contentChars 字符）。
     *
     * @param msgs        目标列表（尾追加）
     * @param tag         tool_call_id 前缀
     * @param calls       工具调用数
     * @param contentChars 每条结果字符数
     */
    private static void addExchange(List<Object> msgs, String tag, int calls, int contentChars) {
        List<com.openjiuwen.core.foundation.llm.schema.ToolCall> tcs = new ArrayList<>();
        for (int c = 0; c < calls; c++) {
            tcs.add(new com.openjiuwen.core.foundation.llm.schema.ToolCall(tag + "-" + c, "function", "verify_combo",
                    "{}", null));
        }
        AssistantMessage am = new AssistantMessage(tag);
        am.setToolCalls(tcs);
        msgs.add(am);
        String content = "x".repeat(contentChars);
        for (int c = 0; c < calls; c++) {
            msgs.add(new ToolMessage(content, tag + "-" + c));
        }
    }

    private static List<Object> conversation(int exchanges, int callsPer, int charsPer) {
        List<Object> msgs = new ArrayList<>();
        msgs.add(new UserMessage("task statement — pin 头部"));
        msgs.add(new UserMessage("K context — pin 头部"));
        for (int i = 0; i < exchanges; i++) {
            addExchange(msgs, "e" + i, callsPer, charsPer);
        }
        return msgs;
    }

    @Test
    void noUsageSignalNoIntervention() {
        TokenGovernorRail gov = new TokenGovernorRail(100_000, 0.8, 5, 0.2, 160);
        List<Object> msgs = conversation(20, 4, 300);
        AgentCallbackContext ctx = ctxWith(msgs);
        gov.beforeModelCall(ctx); // 无 afterModelCall 信号——零干预
        assertThat(sent(ctx)).isEqualTo(msgs);
        assertThat(gov.triggersA() + gov.triggersB()).isZero();
    }

    @Test
    void triggerThresholdIsFloorOfCapTimesTrigger() {
        // 10_001×0.8=8000.8——阈值=8000（floor；ceil/round 会得 8001）。
        // 8000 不触发、8001 触发——锁定向下取整语义（与旧 double 比较严格等价）。
        TokenGovernorRail gov = new TokenGovernorRail(10_001, 0.8, 5, 0.2, 160);
        List<Object> msgs = conversation(20, 4, 300);
        AgentCallbackContext ctx = ctxWith(msgs);
        gov.afterModelCall(report(ctx, 8_000));
        gov.beforeModelCall(ctx);
        assertThat(gov.triggersA() + gov.triggersB()).isZero();

        gov.afterModelCall(report(ctx, 8_001));
        gov.beforeModelCall(ctx);
        assertThat(gov.triggersA()).isEqualTo(1);
    }

    @Test
    void underCapNoIntervention() {
        TokenGovernorRail gov = new TokenGovernorRail(100_000, 0.8, 5, 0.2, 160);
        List<Object> msgs = conversation(20, 4, 300);
        AgentCallbackContext ctx = ctxWith(msgs);
        gov.afterModelCall(report(ctx, 10_000)); // 远低于 80k 线
        gov.beforeModelCall(ctx);
        assertThat(sent(ctx)).isEqualTo(msgs);
        assertThat(gov.lastRealTokens()).isEqualTo(10_000);
        assertThat(gov.peakRealTokens()).isEqualTo(10_000);
    }

    @Test
    void overTriggerStageAClearsOldKeepsRecentAndStructure() {
        // keepRecent=5：A 清第 6 旧及更旧的全部结果内容，最近 5 条原样
        TokenGovernorRail gov = new TokenGovernorRail(10_000, 0.8, 5, 0.05, 160);
        List<Object> msgs = conversation(5, 2, 400); // 10 条结果
        AgentCallbackContext ctx = ctxWith(msgs);
        gov.afterModelCall(report(ctx, 9_500)); // > 8000 触发
        gov.beforeModelCall(ctx);
        List<Object> after = sent(ctx);
        assertThat(gov.triggersA()).isEqualTo(1);
        assertThat(gov.triggersB()).isZero();
        assertThat(gov.clearedResults()).isEqualTo(5); // 10-5 条旧结果被清
        // 结构零删除：类型序列原样 + 墓碑在尾
        assertThat(after.size()).isEqualTo(msgs.size() + 1);
        for (int i = 0; i < msgs.size(); i++) {
            assertThat(after.get(i)).isInstanceOf(msgs.get(i).getClass());
        }
        assertThat(orphanTools(after)).isEmpty();
        // 最近 5 条结果未被清（无 marker），旧的带 marker
        int stubs = 0;
        int intact = 0;
        for (Object m : after) {
            if (m instanceof ToolMessage tm) {
                if (String.valueOf(tm.getContent()).endsWith(TokenGovernorRail.CLEAR_MARKER)) {
                    stubs++;
                } else {
                    intact++;
                }
            }
        }
        assertThat(stubs).isEqualTo(5);
        assertThat(intact).isEqualTo(5);
    }

    @Test
    void stillOverEscalatesStageBEvictsOldExchanges() {
        TokenGovernorRail gov = new TokenGovernorRail(10_000, 0.8, 2, 0.05, 160);
        List<Object> msgs = conversation(6, 2, 300);
        AgentCallbackContext ctx = ctxWith(msgs);
        gov.afterModelCall(report(ctx, 9_500)); // A 轮
        gov.beforeModelCall(ctx);
        assertThat(gov.triggersA()).isEqualTo(1);
        // 下一轮真实仍超（结构主导）→ 升 B
        AgentCallbackContext ctx2 = ctxWith(sent(ctx));
        gov.afterModelCall(report(ctx2, 9_000));
        gov.beforeModelCall(ctx2);
        List<Object> after2 = sent(ctx2);
        assertThat(gov.triggersB()).isEqualTo(1);
        assertThat(gov.evictedExchanges()).isEqualTo(4); // 6 组 → keepRecent=2
        assertThat(orphanTools(after2)).isEmpty();
        assertThat(after2.get(0)).isInstanceOf(UserMessage.class); // 头部恒 pin
    }

    @Test
    void tombstoneDoesNotAccumulateAcrossTriggers() {
        // 承重：连续两轮触发后 [governor] 墓碑只余一条
        // （累积形态在紧 cap 下自造 15-20k tok 噪声——T60 不可接受）
        TokenGovernorRail gov = new TokenGovernorRail(10_000, 0.8, 2, 0.05, 160);
        List<Object> msgs = conversation(8, 2, 500);
        AgentCallbackContext ctx = ctxWith(msgs);
        gov.afterModelCall(report(ctx, 9_500));
        gov.beforeModelCall(ctx);
        AgentCallbackContext ctx2 = ctxWith(sent(ctx));
        // 补新交换再触发第二轮（结构仍超 → B 级也走）
        addExchange(sent(ctx), "e-new", 2, 400);
        gov.afterModelCall(report(ctx2, 9_200));
        gov.beforeModelCall(ctx2);
        long tombs = 0L;
        for (Object m : sent(ctx2)) {
            if (m instanceof UserMessage um && String.valueOf(um.getContent()).startsWith("[governor]")) {
                tombs++;
            }
        }
        assertThat(tombs).isEqualTo(1);
        assertThat(gov.triggersA() + gov.triggersB()).isEqualTo(2);
    }

    @Test
    void constructorValidates() {
        assertThatThrownBy(() -> new TokenGovernorRail(0, 0.8, 5, 0.2, 160))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TokenGovernorRail(1000, 0.5, 0, 0.2, 160))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TokenGovernorRail(1000, 0.5, 5, 0.6, 160))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static List<String> orphanTools(List<Object> msgs) {
        Set<String> callIds = new HashSet<>();
        for (Object m : msgs) {
            if (m instanceof AssistantMessage am && am.getToolCalls() != null) {
                am.getToolCalls().forEach(tc -> callIds.add(tc.getId()));
            }
        }
        List<String> orphans = new ArrayList<>();
        for (Object m : msgs) {
            if (m instanceof ToolMessage tm && !callIds.contains(tm.getToolCallId())) {
                orphans.add(tm.getToolCallId());
            }
        }
        return orphans;
    }
}