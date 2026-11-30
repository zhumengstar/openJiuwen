/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.rail;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UsageMetadata;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;

import java.util.ArrayList;
import java.util.List;

/**
 * Token 总督 rail——实验体制执行器（纯实测语义：usage 权威信号+近期保留）。
 *
 * <p>职责：把可配置的 token 上限（绝对值或比率×模型窗）在 1M 窗模型上
 * 真实封住——实验教训：无 token 级约束时请求静默冲到极大规模
 * 吸收），实验体制（200K 档）失守。
 *
 * <p>计量（v1.3，纯实测——用户裁定"纯工程不创新"）：**零估算器**。
 * <ul>
 *   <li>触发：只看上一次 API 返回的真实 inputTokens（afterModelCall）——
 *       （turn 后以 API usage 对齐本地估计）
 *       v1.2 锚+增量混血均为估算器路线，实测/审计双否，已弃</li>
 *   <li>余量：增长风险由 buffer 吸收（trigger 缺省 0.8=pydantic-ai(vstack)/
 *       OpenHands 开源锚），不预测下一轮</li>
 *   <li>逐出定量：计数政策——Stage A 清旧结果保最近 keepRecent 条
 *       （letta keep_last_n_messages 开源概念，缺省 5 为我方选择）；
 *       Stage B 逐出最旧交换组至剩 keepRecent
 *       组。逐出够不够由下一轮真实 usage 说话（一轮滞后=设计内属性）</li>
 * </ul>
 *
 * <p>级联状态机：超线在上轮执行级上升一级封顶 B（A 不够→B；B 不够→再 B）；
 * 回线复位（下次再超从 A 起步——每轮按需重走）。
 *
 * <p>逐出形态（survey §2.6 五级管线同构）：整工具交换成对逐出（API 配对
 * 约束）、墓碑占位不裸删、头部 2 条恒 pin、token 尾保区（保守上界比率
 * 保守上界换算——仅边界豁免用，非触发计量）。
 *
 * <p>诚实边界：一轮滞后（内容形态突变轮可能突破 cap 一次，下轮真实
 * usage 纠正）；恢复路径/摘要层是 rail v3 Phase 2 物种（S6/S7）。
 *
 * @since 2026-08
 */
public class TokenGovernorRail extends AgentRail {
    /** Stage A 清除标记后缀——幂等判断锚（endsWith 即已清，跳过）。 */
    static final String CLEAR_MARKER = " [governor: old tool result cleared — full state in tool cache]";

    /** token 上限（真实 usage 口径）。 */
    private final long capTokens;

    /** 触发阈值（真实 inputTokens 超过即行动——cap×trigger 向下取整，整数比较避免浮点精度问题）。 */
    private final long triggerThreshold;

    /** Stage A 豁免的最近结果条数（保 5 锚）。 */
    private final int keepRecent;

    /** 尾保区保守字符数（cap×tailFraction/保守上界比率 向下取整——该量消息永不逐）。 */
    private final long tailFloorChars;

    /** Stage A stub 保留头部字符数（0=纯标记；>0=头预览混合）。 */
    private final int stubHead;

    /** 上次真实 inputTokens（-1=尚无实测；触发的唯一信号）。 */
    private long lastRealTokens = -1;

    /** 待执行动作：0=无 1=StageA 2=StageB。 */
    private int pendingAction;

    /** 上轮执行到的级（0=无/已回线，1=A，2=B）——升级记忆。 */
    private int lastActionLevel;

    private long triggersA;
    private long triggersB;
    private long clearedResults;
    private long evictedExchanges;
    private long peakRealTokens;

    /**
     * 构造。
     *
     * @param capTokens token 上限（绝对值；比率口径由调用方折算后传入）
     * @param trigger 触发分数（0,1]——0.8=pydantic-ai(vstack)/OpenHands 开源锚
     * @param keepRecent Stage A 豁免的最近结果条数（≥1；letta keep_last_n 概念，5=我方缺省）
     * @param tailFraction 尾保分数 [0.05, 0.5)——0.2=OpenCode 恒保 40k/200k 开源锚
     * @param stubHead Stage A stub 保留头部字符数（≥0；160=枚举任务保 verdict 首行）
     */
    public TokenGovernorRail(long capTokens, double trigger, int keepRecent, double tailFraction, int stubHead) {
        if (capTokens <= 0 || trigger <= 0 || trigger > 1 || keepRecent < 1) {
            throw new IllegalArgumentException("governor 参数非法：cap=" + capTokens + " trigger=" + trigger + " keepRecent="
                    + keepRecent + " tailFraction=" + tailFraction + " stubHead=" + stubHead);
        }
        if (tailFraction < 0.05 || tailFraction >= 0.5 || stubHead < 0) {
            throw new IllegalArgumentException("governor 参数非法：cap=" + capTokens + " trigger=" + trigger + " keepRecent="
                    + keepRecent + " tailFraction=" + tailFraction + " stubHead=" + stubHead);
        }
        this.capTokens = capTokens;
        this.triggerThreshold = java.math.BigDecimal.valueOf(capTokens).multiply(java.math.BigDecimal.valueOf(trigger))
                .longValue();
        this.keepRecent = keepRecent;
        // 保守上界比率 0.75（tokens/char）——仅尾保边界换算用
        final double upperRatio = 0.75;
        this.tailFloorChars = java.math.BigDecimal.valueOf(capTokens)
                .multiply(java.math.BigDecimal.valueOf(tailFraction))
                .divide(java.math.BigDecimal.valueOf(upperRatio), 0, java.math.RoundingMode.FLOOR).longValue();
        this.stubHead = stubHead;
    }

    /**
     * 真实信号驱动（v1.3 核心）：afterModelCall 读 usage——超线即排动作，
     * 在上轮执行级上升一级封顶 B；回线复位。
     *
     * @param ctx 回调上下文（读 ModelCallInputs.response 的 usage 元数据）
     */
    @Override
    public void afterModelCall(AgentCallbackContext ctx) {
        if (ctx.getInputs() instanceof ModelCallInputs mi && mi.getResponse() instanceof AssistantMessage am) {
            UsageMetadata u = am.getUsageMetadata();
            if (u != null && u.getInputTokens() > 0) {
                lastRealTokens = u.getInputTokens();
                peakRealTokens = Math.max(peakRealTokens, lastRealTokens);
                if (lastRealTokens > triggerThreshold) {
                    pendingAction = lastActionLevel == 0 ? 1 : Math.min(lastActionLevel + 1, 2);
                } else {
                    lastActionLevel = 0; // 回线复位——级联重走
                }
            }
        }
    }

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        if (pendingAction == 0 || !(ctx.getInputs() instanceof ModelCallInputs inputs)
                || inputs.getMessages() == null) {
            return;
        }
        List<Object> msgs = new ArrayList<>(inputs.getMessages());
        long clearsBefore = clearedResults;
        long exchangesBefore = evictedExchanges;
        if (pendingAction == 1) {
            triggersA++;
            clearOldToolResults(msgs);
            lastActionLevel = 1;
        } else {
            triggersB++;
            clearOldToolResults(msgs);
            evictOldExchanges(msgs);
            lastActionLevel = 2;
        }
        pendingAction = 0;
        long roundClears = clearedResults - clearsBefore;
        long roundExchanges = evictedExchanges - exchangesBefore;
        if (roundClears > 0 || roundExchanges > 0) {
            System.getLogger(TokenGovernorRail.class.getName()).log(System.Logger.Level.INFO,
                    "[governor] real={0} > {1} → cleared {2} results" + " + evicted {3} exchanges (keepRecent={4})",
                    lastRealTokens, triggerThreshold, roundClears, roundExchanges, keepRecent);
            // 墓碑替换不累积：逐触发追加会在紧 cap 下
            // 自造 token 噪声——150 触发≈15-20k tok 纯墓碑；改移除旧墓碑后
            // 追加一条新——ContextBudgetRail digest pin 同款模式；仍尾追加
            // （配对边界安全位））
            for (int i = msgs.size() - 1; i >= 0; i--) {
                if (msgs.get(i) instanceof UserMessage um && String.valueOf(um.getContent()).startsWith("[governor]")) {
                    msgs.remove(i);
                    break;
                }
            }
            msgs.add(new UserMessage("[governor] " + roundClears + " old tool results content-cleared (kept first "
                    + stubHead + " chars each) and " + roundExchanges + " tool exchanges evicted to enforce a "
                    + capTokens + "-token context budget (last real usage " + lastRealTokens
                    + "). Tool-side state (verified keys," + " caches) is intact inside the tools — query the summary"
                    + " tool instead of re-scanning."));
        }
        inputs.setMessages(msgs);
    }

    /**
     * Stage A：清除最近 keepRecent 条结果之外的全部旧结果内容（计数政策——不按 token 挑选），保配对结构与调用记录；stub =
     * 头部 stubHead 字符 + 清除标记。
     *
     * @param msgs 当轮 per-call 消息拷贝（原地改写）
     */
    private void clearOldToolResults(List<Object> msgs) {
        // 自尾向前找最近 keepRecent 条 tool 结果的下标——其后（更旧）全清
        int recentFrom = msgs.size();
        int seen = 0;
        for (int i = msgs.size() - 1; i >= 2 && seen < keepRecent; i--) {
            if (msgs.get(i) instanceof ToolMessage) {
                seen++;
                recentFrom = i;
            }
        }
        for (int i = 2; i < recentFrom; i++) {
            if (msgs.get(i) instanceof ToolMessage tm) {
                String c = String.valueOf(tm.getContent());
                if (c.endsWith(CLEAR_MARKER)) {
                    continue; // 幂等：已清不再清
                }
                if (c.length() <= stubHead + CLEAR_MARKER.length()) {
                    continue; // 微结果清了反而变大——净省恒正原则
                }
                msgs.set(i, new ToolMessage(c.substring(0, Math.min(stubHead, c.length())) + CLEAR_MARKER,
                        tm.getToolCallId()));
                clearedResults++;
            }
        }
    }

    /**
     * Stage B：逐出最旧工具交换组（assistant-toolcalls+results 成对——API
     * 配对约束）至只剩 keepRecent 组；组尾伸入尾保区则止。
     *
     * @param msgs 当轮 per-call 消息拷贝（原地改写）
     */
    private void evictOldExchanges(List<Object> msgs) {
        int floor = tailFloor(msgs);
        int exchanges = 0;
        for (Object m : msgs) {
            if (m instanceof AssistantMessage am && am.getToolCalls() != null && !am.getToolCalls().isEmpty()) {
                exchanges++;
            }
        }
        while (exchanges > keepRecent) {
            int groupStart = -1;
            for (int i = 2; i < floor; i++) {
                Object m = msgs.get(i);
                if (m instanceof AssistantMessage am && am.getToolCalls() != null && !am.getToolCalls().isEmpty()) {
                    groupStart = i;
                    break;
                }
            }
            if (groupStart < 0) {
                break; // 可逐区无整组（组尾伸入尾保区）——接受
            }
            int end = groupStart + 1;
            while (end < msgs.size() && msgs.get(end) instanceof ToolMessage) {
                end++;
            }
            msgs.subList(groupStart, end).clear();
            evictedExchanges++;
            exchanges--;
            floor = tailFloor(msgs);
        }
    }

    /**
     * 尾保边界：自末尾向前累计 chars 达尾保区保守字符数的最早
     * 消息下标（该下标及之后永不逐）；保底 2（头部恒 pin）。
     *
     * @param msgs 当轮消息拷贝
     * @return 尾保区最早下标（≥2）
     */
    private int tailFloor(List<Object> msgs) {
        long acc = 0L;
        for (int i = msgs.size() - 1; i >= 2; i--) {
            acc += String.valueOf(contentOf(msgs.get(i))).length();
            if (acc >= tailFloorChars) {
                return i;
            }
        }
        return 2;
    }

    /**
     * 读消息内容（BaseMessage 取 content，其余原样）。
     *
     * @param m 消息对象
     * @return 内容对象（可能为 null——由 String.valueOf 归一）
     */
    private static Object contentOf(Object m) {
        return m instanceof BaseMessage bm ? bm.getContent() : m;
    }

    /**
     * Stage A 触发次数（遥测）。
     *
     * @return 累计触发次数
     */
    public long triggersA() {
        return triggersA;
    }

    /**
     * Stage B 触发次数（遥测）。
     *
     * @return 累计触发次数
     */
    public long triggersB() {
        return triggersB;
    }

    /**
     * Stage A 内容清空数（遥测）。
     *
     * @return 累计清空条数
     */
    public long clearedResults() {
        return clearedResults;
    }

    /**
     * Stage B 逐出交换组数（遥测）。
     *
     * @return 累计逐出组数
     */
    public long evictedExchanges() {
        return evictedExchanges;
    }

    /**
     * 真实 inputTokens 峰值（遥测——溢出安全的直接读数）。
     *
     * @return 观测到的最大 inputTokens
     */
    public long peakRealTokens() {
        return peakRealTokens;
    }

    /**
     * 上次真实 inputTokens（遥测；-1=尚无实测）。
     *
     * @return 最近一次 API 返回的 inputTokens
     */
    public long lastRealTokens() {
        return lastRealTokens;
    }
}