/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.conversation;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 缺陷② 跨会话续写（B-min 读侧桥接）——lead 侧主题回落红绿锁，2026-09-29。
 * 契约：findChaptersByTopic(userId, agentType, excludeConvId, topic) 在同 userId+agentType
 * 的历史会话（updatedAt 倒序=内容新鲜度优先，P6-d 2026-10-08）里找「消息流含主题串且有
 * chapter_chN」的最近一次报告会话，返回章节正文 Map；排除当前会话自身；无匹配返回空 Map
 * （调用方走现状全量写）。
 * 只读不写（桥接落库由 WriteChapterTool 按当前会话 key upsert）。
 */
class ConversationServiceTopicFallbackTest {
    private static final String TOPIC = "示例家电公司尽调报告";

    private static Map<String, Object> msg(String role, String content, String phase) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content);
        if (phase != null) {
            m.put("phase", phase);
        }
        return m;
    }

    // ── 纯函数：extractTopicMatchedChapters（匹配判据） ──

    @Test
    void topicHit_withChapters_extracts() {
        List<Map<String, Object>> msgs = List.of(
            msg("user", "帮我写一份" + TOPIC, null),
            msg("assistant", "第一章正文", "chapter_ch1"),
            msg("assistant", "第二章正文", "chapter_ch2")
        );
        Map<String, String> out = ConversationService.extractTopicMatchedChapters(msgs, TOPIC);
        assertEquals(2, out.size(), "命中会话的全部章应提取");
        assertTrue(out.get("chapter_ch1").contains("第一章"), "chapter_ch1 → 第一章正文");
        assertTrue(out.get("chapter_ch2").contains("第二章"), "chapter_ch2 → 第二章正文");
    }

    @Test
    void topicMiss_returnsEmptyEvenWithChapters() {
        // 防误接续核心判据：消息流不含主题串 → 有已写章也不接续
        List<Map<String, Object>> msgs = List.of(
            msg("user", "写一份示例生物医药公司投价报告", null),
            msg("assistant", "某章正文", "chapter_ch1")
        );
        assertTrue(ConversationService.extractTopicMatchedChapters(msgs, TOPIC).isEmpty(),
            "主题不匹配的会话不得被接续（防跨主题串章）");
    }

    @Test
    void topicHit_withoutChapters_returnsEmpty() {
        // 主题命中但无章（如对话型会话聊到主题词）：无接续价值
        List<Map<String, Object>> msgs = List.of(
            msg("user", "什么是" + TOPIC, null),
            msg("assistant", "示例家电公司是一家…", null)
        );
        assertTrue(ConversationService.extractTopicMatchedChapters(msgs, TOPIC).isEmpty(),
            "无已写章的会话不得作为接续源");
    }

    @Test
    void topicAnchoredInChapterBody_hits() {
        // 章正文锚定主题（skill 契约：章首「报告主题：xxx」）——user 消息不含主题也命中
        List<Map<String, Object>> msgs = List.of(
            msg("user", "开始写吧", null),
            msg("assistant", "## 报告主题\n本次报告主题：" + TOPIC + "。", "chapter_ch1")
        );
        Map<String, String> out = ConversationService.extractTopicMatchedChapters(msgs, TOPIC);
        assertEquals(1, out.size(), "章正文锚定主题应命中");
    }

    @Test
    void blankTopicOrNullMessages_returnsEmpty() {
        assertTrue(ConversationService.extractTopicMatchedChapters(null, TOPIC).isEmpty());
        assertTrue(ConversationService.extractTopicMatchedChapters(List.of(), TOPIC).isEmpty());
        assertTrue(ConversationService.extractTopicMatchedChapters(
            List.of(msg("user", "x", null)), "  ").isEmpty(), "空主题无接续语义");
    }

    // ── service 层：findChaptersByTopic（遍历语义） ──

    private static ConversationEntity conv(String id, String agentType,
                                           String userMsg, boolean hasChapters) {
        ConversationEntity e = new ConversationEntity();
        e.setId(id);
        e.setUserId("u1");
        e.setAgentType(agentType);
        StringBuilder sb = new StringBuilder("[");
        sb.append("{\"role\":\"user\",\"content\":\"").append(userMsg).append("\"}");
        if (hasChapters) {
            sb.append(",{\"role\":\"assistant\",\"content\":\"旧会话第一章\",\"phase\":\"chapter_ch1\"}");
        }
        sb.append("]");
        e.setMessages(sb.toString());
        return e;
    }

    private static ConversationService serviceWith(ConversationEntity... entities) {
        ConversationRepository repo = mock(ConversationRepository.class);
        // P6-d 后主题回落走 updatedAt 倒序（mock 列表序=SQL 结果序）；createdAt 方法仅会话列表用
        when(repo.findByUserIdAndDeletedFalseOrderByUpdatedAtDesc("u1")).thenReturn(List.of(entities));
        return new ConversationService(repo,
            mock(com.openjiuwen.gateway.config.ModelConfigRepository.class));
    }

    @Test
    void findsLatestMatched_andExcludesCurrentSession() {
        // repo 返回 updatedAt 倒序：内容最新在前。当前会话必须被排除，旧会话按新→旧取第一个命中
        ConversationService svc = serviceWith(
            conv("t_cur", "report_agent", "帮我写" + TOPIC, true),      // 当前会话（排除）
            conv("t_older", "report_agent", "写" + TOPIC, true),        // 较旧命中
            conv("t_latest", "report_agent", "写一份" + TOPIC, true)    // 最新命中 → 应选它
        );
        Map<String, String> out = svc.findChaptersByTopic("u1", "report_agent", "t_cur", TOPIC);
        assertEquals(1, out.size());
        assertEquals("旧会话第一章", out.get("chapter_ch1"), "倒序最新优先（mock 列表序即返回序）");
    }

    @Test
    void agentTypeMismatch_skipped() {
        ConversationService svc = serviceWith(
            conv("t_other_agent", "ivd_agent", "写" + TOPIC, true)   // agentType 不同 → 跳过
        );
        assertTrue(svc.findChaptersByTopic("u1", "report_agent", "t_cur", TOPIC).isEmpty(),
            "不同 agentType 的会话不得作为接续源（跨场景隔离）");
    }

    @Test
    void rawNotContainingTopic_notMatched() {
        ConversationService svc = serviceWith(
            conv("t_unrelated", "report_agent", "写一份示例生物医药公司投价报告", true)
        );
        assertTrue(svc.findChaptersByTopic("u1", "report_agent", "t_cur", TOPIC).isEmpty(),
            "消息流不含主题串的会话不得命中");
    }

    @Test
    void blankInputs_returnEmpty() {
        ConversationService svc = serviceWith();
        assertTrue(svc.findChaptersByTopic(null, "a", "t_cur", TOPIC).isEmpty(), "userId 空=无隔离域");
        assertTrue(svc.findChaptersByTopic("u1", "a", "t_cur", "  ").isEmpty(), "主题空无接续语义");
        assertTrue(svc.findChaptersByTopic("u1", "a", "t_cur", null).isEmpty());
    }

    // ── P6-d（2026-10-08）：继承源=内容新鲜度（updatedAt）而非会话创建新鲜度（createdAt） ──

    private static ConversationEntity convWithChapter(String id, String agentType,
                                                      String userMsg, String chapterBody) {
        ConversationEntity e = new ConversationEntity();
        e.setId(id);
        e.setUserId("u1");
        e.setAgentType(agentType);
        e.setMessages("[{\"role\":\"user\",\"content\":\"" + userMsg + "\"},"
            + "{\"role\":\"assistant\",\"content\":\"" + chapterBody + "\",\"phase\":\"chapter_ch1\"}]");
        return e;
    }

    @Test
    void inheritsContentFreshest_notCreatedLatest() {
        // 事故面（P6-d）：A 创建晚但内容旧（建完没再动），B 创建早但当日 revise 过（updatedAt
        // 最新）→ 继承源必须是 B。两种排序各自 stub：createdAt 倒序=[A,B]，updatedAt 倒序=[B,A]
        // （mock 列表序=SQL ORDER BY 结果序，派生查询排序语义由方法名承载）。
        ConversationEntity a = convWithChapter("t_created_new", "report_agent", "写" + TOPIC, "A会话第一章");
        ConversationEntity b = convWithChapter("t_revised_old", "report_agent", "写一份" + TOPIC, "B会话第一章");
        ConversationRepository repo = mock(ConversationRepository.class);
        when(repo.findByUserIdAndDeletedFalseOrderByCreatedAtDesc("u1")).thenReturn(List.of(a, b));
        when(repo.findByUserIdAndDeletedFalseOrderByUpdatedAtDesc("u1")).thenReturn(List.of(b, a));
        ConversationService svc = new ConversationService(repo,
            mock(com.openjiuwen.gateway.config.ModelConfigRepository.class));

        Map<String, String> out = svc.findChaptersByTopic("u1", "report_agent", "t_cur", TOPIC);
        assertEquals("B会话第一章", out.get("chapter_ch1"),
            "继承源=内容最近被更新的会话（updatedAt 倒序），非创建最新（createdAt 倒序）");
    }
}
