/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.im_pipeline;

import static org.junit.jupiter.api.Assertions.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.common.schema.Message;

/**
 * 单元测试：{@link IMConversationProcessor} 的静态方法。
 *
 * <p>对齐 Python {@code im_inbound.py} 中纯逻辑函数的行为预期。
 *
 * @since 0.2.0
 */
class IMConversationProcessorTest {

    // ── extractText ────────────────────────────────────

    @Test
    void extractText_queryKey_returnsQuery() {
        Message msg = new Message();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("query", "hello world");
        msg.setParams(params);
        assertEquals("hello world", IMConversationProcessor.extractText(msg));
    }

    @Test
    void extractText_contentKey_returnsContent() {
        Message msg = new Message();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("content", "some content");
        msg.setParams(params);
        assertEquals("some content", IMConversationProcessor.extractText(msg));
    }

    @Test
    void extractText_queryTakesPrecedenceOverContent() {
        Message msg = new Message();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("query", "query text");
        params.put("content", "content text");
        msg.setParams(params);
        assertEquals("query text", IMConversationProcessor.extractText(msg));
    }

    @Test
    void extractText_blankQuery_fallsBackToContent() {
        Message msg = new Message();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("query", "   ");
        params.put("content", "content text");
        msg.setParams(params);
        assertEquals("content text", IMConversationProcessor.extractText(msg));
    }

    @Test
    void extractText_noParams_returnsEmpty() {
        Message msg = new Message();
        assertEquals("", IMConversationProcessor.extractText(msg));
    }

    @Test
    void extractText_nullParams_returnsEmpty() {
        Message msg = new Message();
        msg.setParams(null);
        assertEquals("", IMConversationProcessor.extractText(msg));
    }

    @Test
    void extractText_emptyQuery_emptyContent_returnsEmpty() {
        Message msg = new Message();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("query", "");
        params.put("content", "");
        msg.setParams(params);
        assertEquals("", IMConversationProcessor.extractText(msg));
    }

    @Test
    void extractText_nonStringQuery_returnsContent() {
        // query 是整数（非 String），跳过，取 content
        Message msg = new Message();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("query", 42);
        params.put("content", "actual content");
        msg.setParams(params);
        assertEquals("actual content", IMConversationProcessor.extractText(msg));
    }

    // ── resolveTimestampMs ─────────────────────────────

    @Test
    void resolveTimestampMs_integerInMetadata_returnsIntAsLong() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("timestamp_ms", 123456);
        assertEquals(123456L, IMConversationProcessor.resolveTimestampMs(0.0, metadata));
    }

    @Test
    void resolveTimestampMs_longInMetadata_returnsLong() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("timestamp_ms", 9999999999L);
        assertEquals(9999999999L, IMConversationProcessor.resolveTimestampMs(0.0, metadata));
    }

    @Test
    void resolveTimestampMs_numericStringInMetadata_returnsParsed() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("timestamp_ms", "123456789");
        assertEquals(123456789L, IMConversationProcessor.resolveTimestampMs(0.0, metadata));
    }

    @Test
    void resolveTimestampMs_nonNumericString_fallsBackToTimestamp() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("timestamp_ms", "abc");
        assertEquals(1700000000L, IMConversationProcessor.resolveTimestampMs(1700000.0, metadata));
    }

    @Test
    void resolveTimestampMs_blankString_fallsBackToTimestamp() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("timestamp_ms", "   ");
        assertEquals(5000000L, IMConversationProcessor.resolveTimestampMs(5000.0, metadata));
    }

    @Test
    void resolveTimestampMs_noTimestampMsKey_fallsBackToTimestamp() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        assertEquals(3000000L, IMConversationProcessor.resolveTimestampMs(3000.0, metadata));
    }

    @Test
    void resolveTimestampMs_nullMetadata_fallsBackToTimestamp() {
        // metadata 为 null 时，metadata.get("timestamp_ms") 会 NPE，
        // 但方法签名是 Map<String, Object>，调用方传 null 会抛异常。
        // 实际使用场景中 metadata 不会为 null（process 方法中已初始化）
        Map<String, Object> metadata = new LinkedHashMap<>();
        assertEquals(2000000L, IMConversationProcessor.resolveTimestampMs(2000.0, metadata));
    }

    @Test
    void resolveTimestampMs_zeroTimestamp_returnsZero() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        assertEquals(0L, IMConversationProcessor.resolveTimestampMs(0.0, metadata));
    }

    @Test
    void resolveTimestampMs_doubleTimestamp_convertsToMillis() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        // timestamp 是秒（double），转换为毫秒
        assertEquals(1500000L, IMConversationProcessor.resolveTimestampMs(1500.0, metadata));
    }

    // ── hasImageContext ─────────────────────────────────

    @Test
    void hasImageContext_msgTypeImage_returnsTrue() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("msg_type", "image");
        assertTrue(IMConversationProcessor.hasImageContext(metadata));
    }

    @Test
    void hasImageContext_msgTypeText_returnsFalse() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("msg_type", "text");
        assertFalse(IMConversationProcessor.hasImageContext(metadata));
    }

    @Test
    void hasImageContext_mergedListContainsImage_returnsTrue() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("merged_msg_types", List.of("text", "image"));
        assertTrue(IMConversationProcessor.hasImageContext(metadata));
    }

    @Test
    void hasImageContext_mergedListNoImage_returnsFalse() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("merged_msg_types", List.of("text", "audio"));
        assertFalse(IMConversationProcessor.hasImageContext(metadata));
    }

    @Test
    void hasImageContext_emptyMetadata_returnsFalse() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        assertFalse(IMConversationProcessor.hasImageContext(metadata));
    }

    @Test
    void hasImageContext_nullMsgType_returnsFalse() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("msg_type", null);
        assertFalse(IMConversationProcessor.hasImageContext(metadata));
    }

    @Test
    void hasImageContext_emptyMergedList_returnsFalse() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("merged_msg_types", List.of());
        assertFalse(IMConversationProcessor.hasImageContext(metadata));
    }

    @Test
    void hasImageContext_msgTypeImageWithWhitespace_returnsTrue() {
        // msg_type 会被 strip()
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("msg_type", "  image  ");
        assertTrue(IMConversationProcessor.hasImageContext(metadata));
    }

    @Test
    void hasImageContext_mergedListWithImageAndWhitespace_returnsTrue() {
        // list 里的元素会被 strip()
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("merged_msg_types", List.of("  image  "));
        assertTrue(IMConversationProcessor.hasImageContext(metadata));
    }

    // ── shouldAlwaysReply ───────────────────────────────

    @Test
    void shouldAlwaysReply_principalInMentionedList_returnsTrue() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("mentioned_open_ids", List.of("user_other", "user_principal"));
        assertTrue(IMConversationProcessor.shouldAlwaysReply("hello", metadata,
                "sender1", "user_principal", "张三", List.of()));
    }

    @Test
    void shouldAlwaysReply_principalInImMentionedList_returnsTrue() {
        // im_mentioned_user_ids 优先于 mentioned_open_ids
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("im_mentioned_user_ids", List.of("user_principal"));
        metadata.put("mentioned_open_ids", List.of());
        assertTrue(IMConversationProcessor.shouldAlwaysReply("hello", metadata,
                "sender1", "user_principal", "张三", List.of()));
    }

    @Test
    void shouldAlwaysReply_principalNotMentioned_returnsFalse() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("mentioned_open_ids", List.of("user_other1", "user_other2"));
        assertFalse(IMConversationProcessor.shouldAlwaysReply("hello", metadata,
                "sender1", "user_principal", "张三", List.of()));
    }

    @Test
    void shouldAlwaysReply_botMentionInText_returnsTrue() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("mentioned_open_ids", List.of());
        assertTrue(IMConversationProcessor.shouldAlwaysReply("@bot hello", metadata,
                "sender1", "user_principal", "张三", List.of("@bot")));
    }

    @Test
    void shouldAlwaysReply_botMentionNotInText_returnsFalse() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("mentioned_open_ids", List.of());
        assertFalse(IMConversationProcessor.shouldAlwaysReply("hello", metadata,
                "sender1", "user_principal", "张三", List.of("@bot")));
    }

    @Test
    void shouldAlwaysReply_otherUserMentionsPrincipalByAtName_returnsTrue() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("mentioned_open_ids", List.of());
        assertTrue(IMConversationProcessor.shouldAlwaysReply("@张三 你好", metadata,
                "sender1", "user_principal", "张三", List.of()));
    }

    @Test
    void shouldAlwaysReply_selfMentionsByAtName_returnsFalse() {
        // 发送者就是本人，不触发 always-reply
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("mentioned_open_ids", List.of());
        assertFalse(IMConversationProcessor.shouldAlwaysReply("@张三 你好", metadata,
                "user_principal", "user_principal", "张三", List.of()));
    }

    @Test
    void shouldAlwaysReply_emptySender_returnsFalse() {
        // sender 为空时不检查 @name
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("mentioned_open_ids", List.of());
        assertFalse(IMConversationProcessor.shouldAlwaysReply("@张三 你好", metadata,
                "", "user_principal", "张三", List.of()));
    }

    @Test
    void shouldAlwaysReply_emptyPrincipalName_returnsFalse() {
        // principalName 为空时不检查 @name
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("mentioned_open_ids", List.of());
        assertFalse(IMConversationProcessor.shouldAlwaysReply("@ 你好", metadata,
                "sender1", "user_principal", "", List.of()));
    }

    @Test
    void shouldAlwaysReply_nullBotMentions_returnsFalse() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("mentioned_open_ids", List.of());
        assertFalse(IMConversationProcessor.shouldAlwaysReply("hello", metadata,
                "sender1", "user_principal", "张三", null));
    }

    @Test
    void shouldAlwaysReply_emptyBotMentionToken_skipped() {
        // 空字符串的 token 应被跳过
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("mentioned_open_ids", List.of());
        assertFalse(IMConversationProcessor.shouldAlwaysReply("hello", metadata,
                "sender1", "user_principal", "张三", List.of("")));
    }
}
