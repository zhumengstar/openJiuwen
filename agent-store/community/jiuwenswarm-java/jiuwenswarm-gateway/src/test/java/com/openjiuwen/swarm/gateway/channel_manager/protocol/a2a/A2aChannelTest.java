/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.channel_manager.protocol.a2a;

import static org.junit.jupiter.api.Assertions.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.common.schema.EventType;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.ReqMethod;

/**
 * 单元测试：{@link A2AChannel} 的静态方法。
 *
 * <p>对齐 Python {@code a2a_connect.py} 中消息映射逻辑。
 *
 * @since 0.2.0
 */
class A2AChannelTest {

    // ── messageToText ──────────────────────────────────

    @Test
    void messageToText_chatError_returnsErrorMessage() {
        Message msg = new Message();
        msg.setType("event");
        msg.setEventType(EventType.CHAT_ERROR);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("error", "something failed");
        msg.setPayload(payload);
        assertEquals("something failed", A2AChannel.messageToText(msg));
    }

    @Test
    void messageToText_chatErrorNoErrorKey_fallsBackToContent() {
        Message msg = new Message();
        msg.setType("event");
        msg.setEventType(EventType.CHAT_ERROR);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", "fallback content");
        msg.setPayload(payload);
        assertEquals("fallback content", A2AChannel.messageToText(msg));
    }

    @Test
    void messageToText_chatErrorNoErrorOrContent_returnsDefault() {
        Message msg = new Message();
        msg.setType("event");
        msg.setEventType(EventType.CHAT_ERROR);
        msg.setPayload(new LinkedHashMap<>());
        assertEquals("agent request failed", A2AChannel.messageToText(msg));
    }

    @Test
    void messageToText_contentKey_returnsContent() {
        Message msg = new Message();
        msg.setType("res");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", "hello world");
        msg.setPayload(payload);
        assertEquals("hello world", A2AChannel.messageToText(msg));
    }

    @Test
    void messageToText_noContentNonEmptyPayload_returnsPayloadString() {
        Message msg = new Message();
        msg.setType("res");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("key", "value");
        msg.setPayload(payload);
        assertTrue(A2AChannel.messageToText(msg).contains("key"));
    }

    @Test
    void messageToText_emptyPayload_returnsEmpty() {
        Message msg = new Message();
        msg.setType("res");
        msg.setPayload(new LinkedHashMap<>());
        assertEquals("", A2AChannel.messageToText(msg));
    }

    // ── isCompletionSentinelText ───────────────────────

    @Test
    void isCompletionSentinelText_singleQuotes_returnsTrue() {
        assertTrue(A2AChannel.isCompletionSentinelText("{'is_complete':true}"));
    }

    @Test
    void isCompletionSentinelText_doubleQuotes_returnsTrue() {
        assertTrue(A2AChannel.isCompletionSentinelText("{\"is_complete\":true}"));
    }

    @Test
    void isCompletionSentinelText_withWhitespace_returnsTrue() {
        assertTrue(A2AChannel.isCompletionSentinelText(" { 'is_complete' : true } "));
    }

    @Test
    void isCompletionSentinelText_uppercase_returnsTrue() {
        // 去空格后 toLowerCase
        assertTrue(A2AChannel.isCompletionSentinelText("{'IS_COMPLETE':TRUE}"));
    }

    @Test
    void isCompletionSentinelText_notSentinel_returnsFalse() {
        assertFalse(A2AChannel.isCompletionSentinelText("hello world"));
    }

    @Test
    void isCompletionSentinelText_isCompleteFalse_returnsFalse() {
        assertFalse(A2AChannel.isCompletionSentinelText("{'is_complete':false}"));
    }

    // ── isTerminalMessage ──────────────────────────────

    @Test
    void isTerminalMessage_resType_returnsTrue() {
        Message msg = new Message();
        msg.setType("res");
        assertTrue(A2AChannel.isTerminalMessage(msg));
    }

    @Test
    void isTerminalMessage_chatError_returnsTrue() {
        Message msg = new Message();
        msg.setType("event");
        msg.setEventType(EventType.CHAT_ERROR);
        assertTrue(A2AChannel.isTerminalMessage(msg));
    }

    @Test
    void isTerminalMessage_chatInterruptResult_returnsTrue() {
        Message msg = new Message();
        msg.setType("event");
        msg.setEventType(EventType.CHAT_INTERRUPT_RESULT);
        assertTrue(A2AChannel.isTerminalMessage(msg));
    }

    @Test
    void isTerminalMessage_isCompleteFlagTrue_returnsTrue() {
        Message msg = new Message();
        msg.setType("event");
        msg.setEventType(EventType.CHAT_DELTA);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("is_complete", true);
        msg.setPayload(payload);
        assertTrue(A2AChannel.isTerminalMessage(msg));
    }

    @Test
    void isTerminalMessage_chatDeltaNotComplete_returnsFalse() {
        Message msg = new Message();
        msg.setType("event");
        msg.setEventType(EventType.CHAT_DELTA);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("is_complete", false);
        msg.setPayload(payload);
        assertFalse(A2AChannel.isTerminalMessage(msg));
    }

    @Test
    void isTerminalMessage_unknownType_returnsFalse() {
        Message msg = new Message();
        msg.setType("unknown");
        assertFalse(A2AChannel.isTerminalMessage(msg));
    }

    // ── buildRequestParams ─────────────────────────────

    @Test
    void buildRequestParams_withQueryAndFiles_returnsBoth() {
        Map<String, Object> file = new LinkedHashMap<>();
        file.put("name", "doc.pdf");
        List<Map<String, Object>> files = List.of(file);
        Map<String, Object> result = A2AChannel.buildRequestParams("hello", files);
        assertEquals("hello", result.get("query"));
        assertNotNull(result.get("files"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> resultFiles = (List<Map<String, Object>>) result.get("files");
        assertEquals(1, resultFiles.size());
    }

    @Test
    void buildRequestParams_nullFiles_returnsQueryOnly() {
        Map<String, Object> result = A2AChannel.buildRequestParams("hello", null);
        assertEquals("hello", result.get("query"));
        assertFalse(result.containsKey("files"));
    }

    @Test
    void buildRequestParams_emptyFiles_returnsQueryOnly() {
        Map<String, Object> result = A2AChannel.buildRequestParams("hello", List.of());
        assertEquals("hello", result.get("query"));
        assertFalse(result.containsKey("files"));
    }

    // ── mapA2aPartsToParams ────────────────────────────

    @Test
    void mapA2aPartsToParams_nullOrEmpty_returnsEmptyQueryAndFiles() {
        Object[] result1 = A2AChannel.mapA2aPartsToParams(null);
        assertEquals("", result1[0]);
        assertTrue(((List<?>) result1[1]).isEmpty());

        Object[] result2 = A2AChannel.mapA2aPartsToParams(List.of());
        assertEquals("", result2[0]);
        assertTrue(((List<?>) result2[1]).isEmpty());
    }

    @Test
    void mapA2aPartsToParams_textOnly_returnsQueryNoFiles() {
        A2AChannel.A2APart part = new A2AChannel.A2APart("hello world");
        Object[] result = A2AChannel.mapA2aPartsToParams(List.of(part));
        assertEquals("hello world", result[0]);
        assertTrue(((List<?>) result[1]).isEmpty());
    }

    @Test
    void mapA2aPartsToParams_multipleTextParts_joinsWithNewline() {
        A2AChannel.A2APart part1 = new A2AChannel.A2APart("hello");
        A2AChannel.A2APart part2 = new A2AChannel.A2APart("world");
        Object[] result = A2AChannel.mapA2aPartsToParams(List.of(part1, part2));
        assertEquals("hello\nworld", result[0]);
    }

    @Test
    void mapA2aPartsToParams_urlPart_returnsFileWithUrl() {
        A2AChannel.A2APart part = new A2AChannel.A2APart();
        part.setUrl("https://example.com/file.pdf");
        part.setFilename("file.pdf");
        part.setMediaType("application/pdf");
        Object[] result = A2AChannel.mapA2aPartsToParams(List.of(part));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> files = (List<Map<String, Object>>) result[1];
        assertEquals(1, files.size());
        assertEquals("https://example.com/file.pdf", files.get(0).get("url"));
        assertEquals("file.pdf", files.get(0).get("filename"));
        assertEquals("application/pdf", files.get(0).get("media_type"));
    }

    @Test
    void mapA2aPartsToParams_dataPart_returnsFileWithData() {
        A2AChannel.A2APart part = new A2AChannel.A2APart();
        part.setData("base64data");
        part.setFilename("image.png");
        Object[] result = A2AChannel.mapA2aPartsToParams(List.of(part));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> files = (List<Map<String, Object>>) result[1];
        assertEquals(1, files.size());
        assertEquals("base64data", files.get(0).get("data"));
        assertEquals("base64", files.get(0).get("encoding"));
    }

    @Test
    void mapA2aPartsToParams_rawPart_returnsFileWithRaw() {
        A2AChannel.A2APart part = new A2AChannel.A2APart();
        part.setRaw("raw_data_here");
        Object[] result = A2AChannel.mapA2aPartsToParams(List.of(part));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> files = (List<Map<String, Object>>) result[1];
        assertEquals(1, files.size());
        assertEquals("raw_data_here", files.get(0).get("raw"));
    }

    @Test
    void mapA2aPartsToParams_textAndUrl_returnsBothQueryAndFile() {
        A2AChannel.A2APart textPart = new A2AChannel.A2APart("query text");
        A2AChannel.A2APart urlPart = new A2AChannel.A2APart();
        urlPart.setUrl("https://example.com/doc.pdf");
        urlPart.setFilename("doc.pdf");
        Object[] result = A2AChannel.mapA2aPartsToParams(List.of(textPart, urlPart));
        assertEquals("query text", result[0]);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> files = (List<Map<String, Object>>) result[1];
        assertEquals(1, files.size());
    }

    // ── messageToA2aParts ──────────────────────────────

    @Test
    void messageToA2aParts_chatError_returnsErrorTextPart() {
        Message msg = new Message();
        msg.setType("event");
        msg.setEventType(EventType.CHAT_ERROR);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("error", "error text");
        msg.setPayload(payload);
        List<A2AChannel.A2APart> parts = A2AChannel.messageToA2aParts(msg, false);
        assertEquals(1, parts.size());
        assertEquals("error text", parts.get(0).getText());
    }

    @Test
    void messageToA2aParts_contentString_returnsTextPart() {
        Message msg = new Message();
        msg.setType("res");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", "hello content");
        msg.setPayload(payload);
        List<A2AChannel.A2APart> parts = A2AChannel.messageToA2aParts(msg, false);
        assertEquals(1, parts.size());
        assertEquals("hello content", parts.get(0).getText());
    }

    @Test
    void messageToA2aParts_completionSentinelContent_skipsIt() {
        Message msg = new Message();
        msg.setType("res");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", "{\"is_complete\":true}");
        msg.setPayload(payload);
        List<A2AChannel.A2APart> parts = A2AChannel.messageToA2aParts(msg, false);
        assertTrue(parts.isEmpty());
    }

    @Test
    void messageToA2aParts_noContent_fallbackToText_returnsTextPart() {
        Message msg = new Message();
        msg.setType("res");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", "actual content");
        msg.setPayload(payload);
        List<A2AChannel.A2APart> parts = A2AChannel.messageToA2aParts(msg, true);
        assertEquals(1, parts.size());
        assertEquals("actual content", parts.get(0).getText());
    }

    @Test
    void messageToA2aParts_emptyPayload_noFallback_returnsEmpty() {
        Message msg = new Message();
        msg.setType("res");
        msg.setPayload(new LinkedHashMap<>());
        List<A2AChannel.A2APart> parts = A2AChannel.messageToA2aParts(msg, false);
        assertTrue(parts.isEmpty());
    }

    @Test
    void messageToA2aParts_emptyPayload_withFallback_returnsTextFromMessageToText() {
        Message msg = new Message();
        msg.setType("res");
        msg.setPayload(new LinkedHashMap<>());
        List<A2AChannel.A2APart> parts = A2AChannel.messageToA2aParts(msg, true);
        // messageToText 对空 payload 返回 ""
        assertEquals(1, parts.size());
        assertEquals("", parts.get(0).getText());
    }

    @Test
    void messageToA2aParts_toolCallEvent_returnsToolCallLabel() {
        Message msg = new Message();
        msg.setType("event");
        msg.setEventType(EventType.CHAT_TOOL_CALL);
        Map<String, Object> payload = new LinkedHashMap<>();
        Map<String, Object> toolCall = new LinkedHashMap<>();
        toolCall.put("name", "search_tool");
        payload.put("tool_call", toolCall);
        msg.setPayload(payload);
        List<A2AChannel.A2APart> parts = A2AChannel.messageToA2aParts(msg, false);
        assertFalse(parts.isEmpty());
        boolean hasToolCall = parts.stream().anyMatch(p -> p.getText() != null && p.getText().contains("[tool_call] search_tool"));
        assertTrue(hasToolCall);
    }

    @Test
    void messageToA2aParts_toolResultEvent_returnsToolResultLabel() {
        Message msg = new Message();
        msg.setType("event");
        msg.setEventType(EventType.CHAT_TOOL_RESULT);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tool_name", "search");
        payload.put("result", "found it");
        msg.setPayload(payload);
        List<A2AChannel.A2APart> parts = A2AChannel.messageToA2aParts(msg, false);
        assertFalse(parts.isEmpty());
        boolean hasToolResult = parts.stream().anyMatch(p -> p.getText() != null && p.getText().contains("[tool_result:search]"));
        assertTrue(hasToolResult);
    }

    @Test
    void messageToA2aParts_filesInPayload_returnsFileParts() {
        Message msg = new Message();
        msg.setType("res");
        Map<String, Object> payload = new LinkedHashMap<>();
        Map<String, Object> file = new LinkedHashMap<>();
        file.put("url", "https://example.com/file.pdf");
        file.put("filename", "file.pdf");
        file.put("media_type", "application/pdf");
        payload.put("files", List.of(file));
        msg.setPayload(payload);
        List<A2AChannel.A2APart> parts = A2AChannel.messageToA2aParts(msg, false);
        assertFalse(parts.isEmpty());
        boolean hasUrlPart = parts.stream().anyMatch(p -> "https://example.com/file.pdf".equals(p.getUrl()));
        assertTrue(hasUrlPart);
    }
}
