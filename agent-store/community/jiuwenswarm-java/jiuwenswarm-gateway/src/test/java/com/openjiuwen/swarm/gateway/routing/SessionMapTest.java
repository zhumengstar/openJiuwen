/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.routing;

import static org.junit.jupiter.api.Assertions.*;

import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

/**
 * 单元测试：{@link SessionMapScope} 的静态方法。
 *
 * <p>对齐 Python {@code session_map.py} 中纯逻辑函数的行为预期。
 *
 * @since 0.2.0
 */
class SessionMapTest {

    // ── SessionMapScope.fromValue ────────────────────────

    @Test
    void scope_fromValue_perChatBot_returnsCorrectEnum() {
        assertEquals(SessionMapScope.PER_CHAT_BOT, SessionMapScope.fromValue("per_chat_bot"));
    }

    @Test
    void scope_fromValue_perChatBotUser_returnsCorrectEnum() {
        assertEquals(SessionMapScope.PER_CHAT_BOT_USER, SessionMapScope.fromValue("per_chat_bot_user"));
    }

    @Test
    void scope_fromValue_unknownValue_throwsIllegalArgumentException() {
        assertThrows(IllegalArgumentException.class, () -> SessionMapScope.fromValue("unknown_scope"));
    }

    @Test
    void scope_fromValue_nullValue_throwsIllegalArgumentException() {
        assertThrows(IllegalArgumentException.class, () -> SessionMapScope.fromValue(null));
    }

    @Test
    void scope_value_returnsCorrectString() {
        assertEquals("per_chat_bot", SessionMapScope.PER_CHAT_BOT.value());
        assertEquals("per_chat_bot_user", SessionMapScope.PER_CHAT_BOT_USER.value());
    }

    // ── makeKey ────────────────────────────────────────

    @Test
    void makeKey_perChatBot_excludesUserId() {
        String key = SessionMapScope.makeKey(
                SessionMapScope.PER_CHAT_BOT,
                "feishu", "chat123", "bot456", "user789");
        assertEquals("feishu::chat123::bot456", key);
    }

    @Test
    void makeKey_perChatBotUser_includesUserId() {
        String key = SessionMapScope.makeKey(
                SessionMapScope.PER_CHAT_BOT_USER,
                "feishu", "chat123", "bot456", "user789");
        assertEquals("feishu::chat123::bot456::user789", key);
    }

    @Test
    void makeKey_perChatBot_sameKeyForDifferentUsers() {
        // 在 PER_CHAT_BOT scope 下，不同 user 的 key 应该相同
        String key1 = SessionMapScope.makeKey(
                SessionMapScope.PER_CHAT_BOT,
                "feishu", "chat123", "bot456", "userA");
        String key2 = SessionMapScope.makeKey(
                SessionMapScope.PER_CHAT_BOT,
                "feishu", "chat123", "bot456", "userB");
        assertEquals(key1, key2);
    }

    @Test
    void makeKey_perChatBotUser_differentKeyForDifferentUsers() {
        // 在 PER_CHAT_BOT_USER scope 下，不同 user 的 key 应该不同
        String key1 = SessionMapScope.makeKey(
                SessionMapScope.PER_CHAT_BOT_USER,
                "feishu", "chat123", "bot456", "userA");
        String key2 = SessionMapScope.makeKey(
                SessionMapScope.PER_CHAT_BOT_USER,
                "feishu", "chat123", "bot456", "userB");
        assertNotEquals(key1, key2);
    }

    @Test
    void makeKey_perChatBot_differentProvider_differentKey() {
        String key1 = SessionMapScope.makeKey(
                SessionMapScope.PER_CHAT_BOT,
                "feishu", "chat123", "bot456", "user789");
        String key2 = SessionMapScope.makeKey(
                SessionMapScope.PER_CHAT_BOT,
                "wechat", "chat123", "bot456", "user789");
        assertNotEquals(key1, key2);
    }

    @Test
    void makeKey_perChatBot_differentChatId_differentKey() {
        String key1 = SessionMapScope.makeKey(
                SessionMapScope.PER_CHAT_BOT,
                "feishu", "chat123", "bot456", "user789");
        String key2 = SessionMapScope.makeKey(
                SessionMapScope.PER_CHAT_BOT,
                "feishu", "chat456", "bot456", "user789");
        assertNotEquals(key1, key2);
    }

    @Test
    void makeKey_perChatBot_differentBotId_differentKey() {
        String key1 = SessionMapScope.makeKey(
                SessionMapScope.PER_CHAT_BOT,
                "feishu", "chat123", "bot456", "user789");
        String key2 = SessionMapScope.makeKey(
                SessionMapScope.PER_CHAT_BOT,
                "feishu", "chat123", "bot789", "user789");
        assertNotEquals(key1, key2);
    }

    // ── makeSessionId ──────────────────────────────────

    @Test
    void makeSessionId_perChatBot_hasCorrectSegmentCount() {
        String sid = SessionMapScope.makeSessionId(
                SessionMapScope.PER_CHAT_BOT,
                "feishu", "chat123", "bot456", "user789");
        // PER_CHAT_BOT: provider::chatId::botId::timestamp::random → 5 segments
        String[] parts = sid.split("::");
        assertEquals(5, parts.length);
    }

    @Test
    void makeSessionId_perChatBotUser_hasCorrectSegmentCount() {
        String sid = SessionMapScope.makeSessionId(
                SessionMapScope.PER_CHAT_BOT_USER,
                "feishu", "chat123", "bot456", "user789");
        // PER_CHAT_BOT_USER: provider::chatId::botId::userId::timestamp::random → 6 segments
        String[] parts = sid.split("::");
        assertEquals(6, parts.length);
    }

    @Test
    void makeSessionId_perChatBot_excludesUserId() {
        String sid = SessionMapScope.makeSessionId(
                SessionMapScope.PER_CHAT_BOT,
                "feishu", "chat123", "bot456", "user789");
        // user789 不应出现在 PER_CHAT_BOT 的 session id 中
        // 注意：timestamp 和 random 是 hex，不包含 "user789"
        assertFalse(sid.contains("user789"));
    }

    @Test
    void makeSessionId_perChatBotUser_includesUserId() {
        String sid = SessionMapScope.makeSessionId(
                SessionMapScope.PER_CHAT_BOT_USER,
                "feishu", "chat123", "bot456", "user789");
        assertTrue(sid.contains("user789"));
    }

    @Test
    void makeSessionId_perChatBot_startsProviderAndChatAndBot() {
        String sid = SessionMapScope.makeSessionId(
                SessionMapScope.PER_CHAT_BOT,
                "feishu", "chat123", "bot456", "user789");
        assertTrue(sid.startsWith("feishu::chat123::bot456::"));
    }

    @Test
    void makeSessionId_perChatBotUser_startsProviderChatBotUser() {
        String sid = SessionMapScope.makeSessionId(
                SessionMapScope.PER_CHAT_BOT_USER,
                "feishu", "chat123", "bot456", "user789");
        assertTrue(sid.startsWith("feishu::chat123::bot456::user789::"));
    }

    @Test
    void makeSessionId_timestampAndRandomAreHex() {
        // 最后两段是 hex timestamp 和 6 字符 hex random
        String sid = SessionMapScope.makeSessionId(
                SessionMapScope.PER_CHAT_BOT,
                "feishu", "chat123", "bot456", "user789");
        String[] parts = sid.split("::");
        // timestamp（第4段）和 random（第5段）都应是 hex
        String timestamp = parts[3];
        String random = parts[4];
        assertTrue(isHexString(timestamp), "timestamp should be hex: " + timestamp);
        assertTrue(isHexString(random), "random should be hex: " + random);
    }

    @Test
    void makeSessionId_randomSuffixIs6HexChars() {
        String sid = SessionMapScope.makeSessionId(
                SessionMapScope.PER_CHAT_BOT,
                "feishu", "chat123", "bot456", "user789");
        String[] parts = sid.split("::");
        String random = parts[4];
        // 3 bytes = 6 hex chars
        assertEquals(6, random.length());
    }

    @Test
    void makeSessionId_twoCalls_produceDifferentIds() {
        // 两次调用应产生不同的 session id（时间戳或随机数不同）
        String sid1 = SessionMapScope.makeSessionId(
                SessionMapScope.PER_CHAT_BOT,
                "feishu", "chat123", "bot456", "user789");
        String sid2 = SessionMapScope.makeSessionId(
                SessionMapScope.PER_CHAT_BOT,
                "feishu", "chat123", "bot456", "user789");
        assertNotEquals(sid1, sid2);
    }

    @Test
    void makeSessionId_perChatBotUser_twoCalls_produceDifferentIds() {
        String sid1 = SessionMapScope.makeSessionId(
                SessionMapScope.PER_CHAT_BOT_USER,
                "feishu", "chat123", "bot456", "user789");
        String sid2 = SessionMapScope.makeSessionId(
                SessionMapScope.PER_CHAT_BOT_USER,
                "feishu", "chat123", "bot456", "user789");
        assertNotEquals(sid1, sid2);
    }

    private static boolean isHexString(String s) {
        return s != null && !s.isEmpty()
                && Pattern.compile("^[0-9a-fA-F]+$").matcher(s).matches();
    }
}
