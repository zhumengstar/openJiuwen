/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.support;

import com.moaagent.agent.discovery.CandidateCard;
import com.openjiuwen.core.session.AgentSessionApi;

import java.util.List;

/**
 * 构造会话及候选日志摘要，限制字段长度并替换控制字符。
 *
 * @since 0.1.0
 */
public final class LogFields {
    private LogFields() {
    }

    /**
     * 规范日志字段，防止换行等控制字符破坏日志结构。
     *
     * @param value 待转换或校验的值
     * @return 规范日志字段，防止换行等控制字符破坏日志结构
     */
    public static String text(String value) {
        if (value == null) {
            return "-";
        }
        String bounded = value.substring(0, Math.min(value.length(), 160));
        return bounded.replaceAll("[\\p{Cntrl}\\p{Zl}\\p{Zp}]", "_") + (value.length() > 160 ? "..." : "");
    }

    /**
     * 提取可安全打印的会话标识。
     *
     * @param session 当前请求所属会话
     * @return 提取可安全打印的会话标识
     */
    public static String session(AgentSessionApi session) {
        return session == null ? "-" : text(session.getSessionId());
    }

    /**
     * 生成不包含业务输入和结果的候选日志摘要。
     *
     * @param card 能力候选定义
     * @return 生成不包含业务输入和结果的候选日志摘要
     */
    public static String candidate(CandidateCard card) {
        return card == null ? "-" : "{id=" + text(card.id()) + ",adapter=" + text(card.adapter())
                + ",intent=" + text(card.intent()) + ",kind=" + card.kind() + ",risk=" + card.risk() + "}";
    }

    /**
     * 批量生成不包含业务输入和结果的候选日志摘要。
     *
     * @param cards 待记录的能力候选列表
     * @return 批量生成不包含业务输入和结果的候选日志摘要
     */
    public static List<String> candidates(List<CandidateCard> cards) {
        return cards.stream().limit(10).map(LogFields::candidate).toList();
    }
}
