/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.conversation;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SmallTalkHistoryBuffer 测试 —— 欢迎页闲聊多轮上下文缓冲语义。
 *
 * <p>背景（2026-09-17 修复）：欢迎页闲聊不建会话不落库（!548 拍板），多轮闲聊时
 * IntentRouterAgent 历史恒空导致上下文丢失。本缓冲按 sessionId 记录问答轮次，
 * 路由/回答时兜底合并进历史；路由命中后 clear 防双源混串。</p>
 */
class SmallTalkHistoryBufferTest {
    @Test
    void appendRoundRecordsUserAndAssistantPair() {
        SmallTalkHistoryBuffer buf = new SmallTalkHistoryBuffer(50);
        buf.appendRound("s1", "你好，你能做什么？", "我可以生成各类金融研调报告。");
        List<Map<String, Object>> hist = buf.history("s1");
        assertEquals(2, hist.size());
        assertEquals("user", hist.get(0).get("role"));
        assertEquals("你好，你能做什么？", hist.get(0).get("content"));
        assertEquals("assistant", hist.get(1).get("role"));
        assertEquals("我可以生成各类金融研调报告。", hist.get(1).get("content"));
    }

    @Test
    void multipleRoundsPreserveOrder() {
        SmallTalkHistoryBuffer buf = new SmallTalkHistoryBuffer(50);
        buf.appendRound("s1", "第一问", "第一答");
        buf.appendRound("s1", "第二问", "第二答");
        List<Map<String, Object>> hist = buf.history("s1");
        assertEquals(4, hist.size());
        assertEquals("第一问", hist.get(0).get("content"));
        assertEquals("第二问", hist.get(2).get("content"));
    }

    @Test
    void perSessionCapTrimsOldest() {
        SmallTalkHistoryBuffer buf = new SmallTalkHistoryBuffer(12);  // 显式传旧默认上限，裁剪断言语义不变
        for (int i = 1; i <= 10; i++) {
            buf.appendRound("s1", "问" + i, "答" + i);  // 10 轮 = 20 条 > 上限 12
        }
        List<Map<String, Object>> hist = buf.history("s1");
        assertEquals(12, hist.size());
        // 最旧的轮次被裁掉：10 轮 20 条裁到 12 条 = 保留第 5~10 轮
        assertEquals("问5", hist.get(0).get("content"));
        assertEquals("答10", hist.get(hist.size() - 1).get("content"));
    }

    @Test
    void blankMessagesAreSkipped() {
        SmallTalkHistoryBuffer buf = new SmallTalkHistoryBuffer(50);
        buf.appendRound("s1", "", "仅答");
        buf.appendRound("s1", null, "  ");
        buf.appendRound("s1", "仅问", null);
        List<Map<String, Object>> hist = buf.history("s1");
        assertEquals(2, hist.size());
        assertEquals("assistant", hist.get(0).get("role"));
        assertEquals("user", hist.get(1).get("role"));
    }

    @Test
    void unknownSessionReturnsEmpty() {
        SmallTalkHistoryBuffer buf = new SmallTalkHistoryBuffer(50);
        assertTrue(buf.history("nobody").isEmpty());
        assertTrue(buf.history(null).isEmpty());
        assertTrue(buf.history("  ").isEmpty());
    }

    @Test
    void clearRemovesSessionBuffer() {
        SmallTalkHistoryBuffer buf = new SmallTalkHistoryBuffer(50);
        buf.appendRound("s1", "问", "答");
        buf.clear("s1");
        assertTrue(buf.history("s1").isEmpty());
        buf.clear("nobody");  // 不存在的会话清除不抛
    }

    @Test
    void blankSessionIdIsIgnored() {
        SmallTalkHistoryBuffer buf = new SmallTalkHistoryBuffer(50);
        buf.appendRound(null, "问", "答");
        buf.appendRound("", "问", "答");
        buf.appendRound("  ", "问", "答");
        assertTrue(buf.history(null).isEmpty());
    }
}
