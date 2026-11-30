/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.channel_manager.im_platforms.feishu;

import static org.junit.jupiter.api.Assertions.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * 单元测试：{@link FeishuChannel} 的静态方法。
 *
 * <p>对齐 Python {@code feishu_channel.py} 中纯逻辑函数的行为预期。
 *
 * @since 0.2.0
 */
class FeishuChannelTest {

    // ── shouldSendGroupAck ─────────────────────────────

    @Test
    void shouldSendGroupAck_nullMetadata_returnsFalse() {
        assertFalse(FeishuChannel.shouldSendGroupAck(null));
    }

    @Test
    void shouldSendGroupAck_isCronJob_returnsFalse() {
        Map<String, Object> md = baseGroupAckMetadata();
        md.put("is_cron_job", true);
        assertFalse(FeishuChannel.shouldSendGroupAck(md));
    }

    @Test
    void shouldSendGroupAck_replyScopeNotDm_returnsFalse() {
        Map<String, Object> md = baseGroupAckMetadata();
        md.put("reply_scope", "group");
        assertFalse(FeishuChannel.shouldSendGroupAck(md));
    }

    @Test
    void shouldSendGroupAck_replyReasonNotTargetUser_returnsFalse() {
        Map<String, Object> md = baseGroupAckMetadata();
        md.put("reply_reason", "other_reason");
        assertFalse(FeishuChannel.shouldSendGroupAck(md));
    }

    @Test
    void shouldSendGroupAck_noFeishuChatId_returnsFalse() {
        Map<String, Object> md = baseGroupAckMetadata();
        md.put("feishu_chat_id", "");
        assertFalse(FeishuChannel.shouldSendGroupAck(md));
    }

    @Test
    void shouldSendGroupAck_replyPersonalActionFalse_returnsFalse() {
        Map<String, Object> md = baseGroupAckMetadata();
        md.put("reply_personal_action", false);
        assertFalse(FeishuChannel.shouldSendGroupAck(md));
    }

    @Test
    void shouldSendGroupAck_mentionedTargetUser_allTrue_returnsTrue() {
        Map<String, Object> md = baseGroupAckMetadata();
        md.put("reply_reason", "mentioned_target_user");
        assertTrue(FeishuChannel.shouldSendGroupAck(md));
    }

    @Test
    void shouldSendGroupAck_processorTargetUser_allTrue_returnsTrue() {
        Map<String, Object> md = baseGroupAckMetadata();
        md.put("reply_reason", "processor_target_user");
        assertTrue(FeishuChannel.shouldSendGroupAck(md));
    }

    @Test
    void shouldSendGroupAck_isCronJobTrueString_returnsFalse() {
        // boolVal 把 "true" 字符串视为 true
        Map<String, Object> md = baseGroupAckMetadata();
        md.put("is_cron_job", "true");
        assertFalse(FeishuChannel.shouldSendGroupAck(md));
    }

    @Test
    void shouldSendGroupAck_isCronJobOneInt_returnsFalse() {
        // boolVal 把数字 1 视为 true
        Map<String, Object> md = baseGroupAckMetadata();
        md.put("is_cron_job", 1);
        assertFalse(FeishuChannel.shouldSendGroupAck(md));
    }

    @Test
    void shouldSendGroupAck_replyPersonalActionYesString_returnsTrue() {
        // boolVal 把 "yes" 视为 true
        Map<String, Object> md = baseGroupAckMetadata();
        md.put("reply_personal_action", "yes");
        assertTrue(FeishuChannel.shouldSendGroupAck(md));
    }

    private Map<String, Object> baseGroupAckMetadata() {
        Map<String, Object> md = new LinkedHashMap<>();
        md.put("is_cron_job", false);
        md.put("reply_scope", "dm");
        md.put("reply_reason", "mentioned_target_user");
        md.put("feishu_chat_id", "oc_test_chat");
        md.put("reply_personal_action", true);
        return md;
    }

    // ── shouldSendInteractionAck ───────────────────────

    @Test
    void shouldSendInteractionAck_nullMetadata_returnsFalse() {
        assertFalse(FeishuChannel.shouldSendInteractionAck(null));
    }

    @Test
    void shouldSendInteractionAck_isCronJob_returnsFalse() {
        Map<String, Object> md = baseInteractionAckMetadata();
        md.put("is_cron_job", true);
        assertFalse(FeishuChannel.shouldSendInteractionAck(md));
    }

    @Test
    void shouldSendInteractionAck_noInteractionFlags_returnsFalse() {
        Map<String, Object> md = baseInteractionAckMetadata();
        md.put("interaction_mention_user", false);
        md.put("interaction_question", false);
        assertFalse(FeishuChannel.shouldSendInteractionAck(md));
    }

    @Test
    void shouldSendInteractionAck_mentionUserTrue_chatIdPresent_returnsTrue() {
        Map<String, Object> md = baseInteractionAckMetadata();
        md.put("interaction_mention_user", true);
        assertTrue(FeishuChannel.shouldSendInteractionAck(md));
    }

    @Test
    void shouldSendInteractionAck_questionTrue_chatIdPresent_returnsTrue() {
        Map<String, Object> md = baseInteractionAckMetadata();
        md.put("interaction_question", true);
        assertTrue(FeishuChannel.shouldSendInteractionAck(md));
    }

    @Test
    void shouldSendInteractionAck_mentionUserTrue_noChatId_returnsFalse() {
        Map<String, Object> md = baseInteractionAckMetadata();
        md.put("interaction_mention_user", true);
        md.put("feishu_chat_id", "");
        assertFalse(FeishuChannel.shouldSendInteractionAck(md));
    }

    private Map<String, Object> baseInteractionAckMetadata() {
        Map<String, Object> md = new LinkedHashMap<>();
        md.put("is_cron_job", false);
        md.put("interaction_mention_user", false);
        md.put("interaction_question", false);
        md.put("feishu_chat_id", "oc_test_chat");
        return md;
    }

    // ── shouldSendGroupProgressHint ────────────────────

    @Test
    void shouldSendGroupProgressHint_nullMetadata_returnsFalse() {
        assertFalse(FeishuChannel.shouldSendGroupProgressHint(null));
    }

    @Test
    void shouldSendGroupProgressHint_groupChatWithChatId_returnsTrue() {
        Map<String, Object> md = new LinkedHashMap<>();
        md.put("chat_type", "group");
        md.put("feishu_chat_id", "oc_chat123");
        assertTrue(FeishuChannel.shouldSendGroupProgressHint(md));
    }

    @Test
    void shouldSendGroupProgressHint_dmChat_returnsFalse() {
        Map<String, Object> md = new LinkedHashMap<>();
        md.put("chat_type", "dm");
        md.put("feishu_chat_id", "oc_chat123");
        assertFalse(FeishuChannel.shouldSendGroupProgressHint(md));
    }

    @Test
    void shouldSendGroupProgressHint_groupChatNoChatId_returnsFalse() {
        Map<String, Object> md = new LinkedHashMap<>();
        md.put("chat_type", "group");
        md.put("feishu_chat_id", "");
        assertFalse(FeishuChannel.shouldSendGroupProgressHint(md));
    }

    @Test
    void shouldSendGroupProgressHint_groupChatWithWhitespaceChatId_returnsFalse() {
        // strip().isEmpty() → 只有空格的 chat_id 视为空
        Map<String, Object> md = new LinkedHashMap<>();
        md.put("chat_type", "group");
        md.put("feishu_chat_id", "   ");
        assertFalse(FeishuChannel.shouldSendGroupProgressHint(md));
    }

    // ── normalizeGroupAckText ──────────────────────────

    @Test
    void normalizeGroupAckText_normalText_returnsAsIs() {
        assertEquals("你好，收到", FeishuChannel.normalizeGroupAckText("张三", "你好，收到"));
    }

    @Test
    void normalizeGroupAckText_nullText_returnsEmpty() {
        assertEquals("", FeishuChannel.normalizeGroupAckText("张三", null));
    }

    @Test
    void normalizeGroupAckText_emptyText_returnsEmpty() {
        assertEquals("", FeishuChannel.normalizeGroupAckText("张三", ""));
    }

    @Test
    void normalizeGroupAckText_containsTargetName_returnsEmpty() {
        assertEquals("", FeishuChannel.normalizeGroupAckText("张三", "张三你好"));
    }

    @Test
    void normalizeGroupAckText_containsForbiddenPhrase_已提醒_returnsEmpty() {
        assertEquals("", FeishuChannel.normalizeGroupAckText(null, "已提醒张三"));
    }

    @Test
    void normalizeGroupAckText_containsForbiddenPhrase_帮你_returnsEmpty() {
        assertEquals("", FeishuChannel.normalizeGroupAckText(null, "我帮你处理"));
    }

    @Test
    void normalizeGroupAckText_multilineText_takesFirstLine() {
        assertEquals("第一行", FeishuChannel.normalizeGroupAckText(null, "第一行\n第二行"));
    }

    @Test
    void normalizeGroupAckText_collapsesWhitespace() {
        assertEquals("你好 收到", FeishuChannel.normalizeGroupAckText(null, "你好    收到"));
    }

    @Test
    void normalizeGroupAckText_stripsSurroundingQuotes() {
        // stripQuotes 会剥离两侧的引号
        assertEquals("你好", FeishuChannel.normalizeGroupAckText(null, "\"你好\""));
    }

    @Test
    void normalizeGroupAckText_stripsCurlyQuotes() {
        assertEquals("你好", FeishuChannel.normalizeGroupAckText(null, "\u201C你好\u201D"));
    }

    @Test
    void normalizeGroupAckText_stripsCJKCornerQuotes() {
        assertEquals("你好", FeishuChannel.normalizeGroupAckText(null, "\u300C你好\u300D"));
    }

    // ── stringifyValue ─────────────────────────────────

    @Test
    void stringifyValue_null_returnsEmpty() {
        assertEquals("", FeishuChannel.stringifyValue(null));
    }

    @Test
    void stringifyValue_string_returnsSelf() {
        assertEquals("hello", FeishuChannel.stringifyValue("hello"));
    }

    @Test
    void stringifyValue_integer_returnsString() {
        assertEquals("42", FeishuChannel.stringifyValue(42));
    }

    @Test
    void stringifyValue_boolean_returnsString() {
        assertEquals("true", FeishuChannel.stringifyValue(true));
    }

    @Test
    void stringifyValue_map_returnsJson() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", "value");
        String result = FeishuChannel.stringifyValue(m);
        assertEquals("{\"key\":\"value\"}", result);
    }

    @Test
    void stringifyValue_list_returnsJsonArray() {
        List<String> list = List.of("a", "b");
        String result = FeishuChannel.stringifyValue(list);
        assertEquals("[\"a\",\"b\"]", result);
    }

    // ── looksLikeSkillsErrorPayload ────────────────────

    @Test
    void looksLikeSkillsErrorPayload_null_returnsFalse() {
        assertFalse(FeishuChannel.looksLikeSkillsErrorPayload(null));
    }

    @Test
    void looksLikeSkillsErrorPayload_noErrorKey_returnsFalse() {
        Map<String, Object> md = new LinkedHashMap<>();
        md.put("data", "something");
        assertFalse(FeishuChannel.looksLikeSkillsErrorPayload(md));
    }

    @Test
    void looksLikeSkillsErrorPayload_onlyErrorKey_returnsTrue() {
        Map<String, Object> md = new LinkedHashMap<>();
        md.put("error", "something went wrong");
        assertTrue(FeishuChannel.looksLikeSkillsErrorPayload(md));
    }

    @Test
    void looksLikeSkillsErrorPayload_errorAndContentKey_returnsFalse() {
        Map<String, Object> md = new LinkedHashMap<>();
        md.put("error", "something went wrong");
        md.put("content", "actual content");
        assertFalse(FeishuChannel.looksLikeSkillsErrorPayload(md));
    }

    @Test
    void looksLikeSkillsErrorPayload_errorAndOutputKey_returnsFalse() {
        Map<String, Object> md = new LinkedHashMap<>();
        md.put("error", "something went wrong");
        md.put("output", "actual output");
        assertFalse(FeishuChannel.looksLikeSkillsErrorPayload(md));
    }

    @Test
    void looksLikeSkillsErrorPayload_errorAndEventTypeKey_returnsFalse() {
        Map<String, Object> md = new LinkedHashMap<>();
        md.put("error", "something went wrong");
        md.put("event_type", "skills.list");
        assertFalse(FeishuChannel.looksLikeSkillsErrorPayload(md));
    }

    // ── truncateText ───────────────────────────────────

    @Test
    void truncateText_null_returnsEmpty() {
        assertEquals("", FeishuChannel.truncateText(null, 10));
    }

    @Test
    void truncateText_shortText_returnsAsIs() {
        assertEquals("hello", FeishuChannel.truncateText("hello", 10));
    }

    @Test
    void truncateText_exactLength_returnsAsIs() {
        assertEquals("hello", FeishuChannel.truncateText("hello", 5));
    }

    @Test
    void truncateText_tooLong_truncatesWithEllipsis() {
        assertEquals("hel...", FeishuChannel.truncateText("hello world", 3));
    }

    @Test
    void truncateText_zeroMaxLength_returnsEllipsis() {
        assertEquals("...", FeishuChannel.truncateText("hello", 0));
    }

    // ── fallbackGroupAck ───────────────────────────────

    @Test
    void fallbackGroupAck_returnsDefaultText() {
        assertEquals("收到，我稍后回复你。", FeishuChannel.fallbackGroupAck());
    }

    // ── mergeStreamAndFinalContent ─────────────────────

    @Test
    void mergeStream_nullStream_returnsFinal() {
        assertEquals("final", FeishuChannel.mergeStreamAndFinalContent(null, "final"));
    }

    @Test
    void mergeStream_nullFinal_returnsStream() {
        assertEquals("stream", FeishuChannel.mergeStreamAndFinalContent("stream", null));
    }

    @Test
    void mergeStream_emptyStream_returnsFinal() {
        assertEquals("final", FeishuChannel.mergeStreamAndFinalContent("", "final"));
    }

    @Test
    void mergeStream_emptyFinal_returnsStream() {
        assertEquals("stream", FeishuChannel.mergeStreamAndFinalContent("stream", ""));
    }

    @Test
    void mergeStream_finalStartsWithStream_returnsFinal() {
        assertEquals("hello world", FeishuChannel.mergeStreamAndFinalContent("hello", "hello world"));
    }

    @Test
    void mergeStream_streamStartsWithFinal_returnsStream() {
        assertEquals("hello world", FeishuChannel.mergeStreamAndFinalContent("hello world", "hello"));
    }

    @Test
    void mergeStream_bothDifferent_returnsFinal() {
        assertEquals("final answer", FeishuChannel.mergeStreamAndFinalContent("stream", "final answer"));
    }

    // ── extractPreferredText ───────────────────────────

    @Test
    void extractPreferredText_null_returnsEmpty() {
        assertEquals("", FeishuChannel.extractPreferredText(null));
    }

    @Test
    void extractPreferredText_string_returnsStripped() {
        assertEquals("hello", FeishuChannel.extractPreferredText("  hello  "));
    }

    @Test
    void extractPreferredText_mapWithOutput_returnsOutput() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("output", "result text");
        assertEquals("result text", FeishuChannel.extractPreferredText(m));
    }

    @Test
    void extractPreferredText_mapWithContent_returnsContent() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("content", "content text");
        assertEquals("content text", FeishuChannel.extractPreferredText(m));
    }

    @Test
    void extractPreferredText_mapNoPreferredKey_returnsEmpty() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("other", "value");
        assertEquals("", FeishuChannel.extractPreferredText(m));
    }

    @Test
    void extractPreferredText_listOfStrings_returnsJoined() {
        List<String> list = List.of("a", "b", "c");
        assertEquals("a, b, c", FeishuChannel.extractPreferredText(list));
    }

    @Test
    void extractPreferredText_integer_returnsString() {
        assertEquals("42", FeishuChannel.extractPreferredText(42));
    }

    // ── parseMarkdownTable ─────────────────────────────

    @Test
    void parseMarkdownTable_validTable_returnsDivWithLarkMd() {
        String table = "| Name | Age |\n|---|---|\n| Alice | 30 |\n| Bob | 25 |";
        Map<String, Object> result = FeishuChannel.parseMarkdownTable(table);
        assertNotNull(result);
        assertEquals("div", result.get("tag"));
        @SuppressWarnings("unchecked")
        Map<String, Object> text = (Map<String, Object>) result.get("text");
        assertEquals("lark_md", text.get("tag"));
        String content = (String) text.get("content");
        assertTrue(content.contains("Name"));
        assertTrue(content.contains("Alice"));
        assertTrue(content.contains("Bob"));
    }

    @Test
    void parseMarkdownTable_singleRow_returnsNull() {
        assertNull(FeishuChannel.parseMarkdownTable("| only one row |"));
    }

    @Test
    void parseMarkdownTable_emptyString_returnsNull() {
        assertNull(FeishuChannel.parseMarkdownTable(""));
    }

    @Test
    void parseMarkdownTable_null_throwsNPE() {
        // 源码直接调用 tableText.strip()，没有 null 检查
        assertThrows(NullPointerException.class, () -> FeishuChannel.parseMarkdownTable(null));
    }

    @Test
    void parseMarkdownTable_lineWithoutPipe_returnsNull() {
        // 非表格行（不以 | 开头）→ 返回 null
        String table = "Name | Age\nnot a table row";
        assertNull(FeishuChannel.parseMarkdownTable(table));
    }

    @Test
    void parseMarkdownTable_onlyHeaderAndSeparator_returnsNull() {
        // 分隔符行被 regex 过滤掉，只剩 1 行 header < 2 → null
        String table = "| Name | Age |\n|---|---|";
        assertNull(FeishuChannel.parseMarkdownTable(table));
    }

    // ── isControlMessage ───────────────────────────────

    @Test
    void isControlMessage_slashCommand_returnsTrue() {
        assertTrue(FeishuChannel.isControlMessage("/mode agent"));
    }

    @Test
    void isControlMessage_slashWithSpaces_returnsTrue() {
        assertTrue(FeishuChannel.isControlMessage("  /skills list  "));
    }

    @Test
    void isControlMessage_doubleSlash_returnsFalse() {
        // // 不视为控制消息
        assertFalse(FeishuChannel.isControlMessage("//comment"));
    }

    @Test
    void isControlMessage_plainText_returnsFalse() {
        assertFalse(FeishuChannel.isControlMessage("hello world"));
    }

    @Test
    void isControlMessage_null_returnsFalse() {
        assertFalse(FeishuChannel.isControlMessage(null));
    }

    @Test
    void isControlMessage_emptyString_returnsFalse() {
        assertFalse(FeishuChannel.isControlMessage(""));
    }

    @Test
    void isControlMessage_blankString_returnsFalse() {
        assertFalse(FeishuChannel.isControlMessage("   "));
    }
}
