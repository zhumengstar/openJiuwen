/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.channel_manager.protocol.acp;

import static org.junit.jupiter.api.Assertions.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * 单元测试：{@link AcpChannel} 的静态方法。
 *
 * <p>对齐 Python {@code acp_connect.py} 中 JSON-RPC 判定与 prompt 提取逻辑。
 *
 * @since 0.2.0
 */
class AcpChannelTest {

    // ── isJsonrpcRequest ───────────────────────────────

    @Test
    void isJsonrpcRequest_validRequest_returnsTrue() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("jsonrpc", "2.0");
        data.put("method", "session/prompt");
        data.put("id", "1");
        assertTrue(AcpChannel.isJsonrpcRequest(data));
    }

    @Test
    void isJsonrpcRequest_missingJsonrpc_returnsFalse() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("method", "session/prompt");
        data.put("id", "1");
        assertFalse(AcpChannel.isJsonrpcRequest(data));
    }

    @Test
    void isJsonrpcRequest_wrongVersion_returnsFalse() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("jsonrpc", "1.0");
        data.put("method", "session/prompt");
        assertFalse(AcpChannel.isJsonrpcRequest(data));
    }

    @Test
    void isJsonrpcRequest_methodNotString_returnsFalse() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("jsonrpc", "2.0");
        data.put("method", 42);
        assertFalse(AcpChannel.isJsonrpcRequest(data));
    }

    @Test
    void isJsonrpcRequest_missingMethod_returnsFalse() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("jsonrpc", "2.0");
        data.put("id", "1");
        assertFalse(AcpChannel.isJsonrpcRequest(data));
    }

    @Test
    void isJsonrpcRequest_notificationWithoutId_returnsTrue() {
        // JSON-RPC notification：有 method 无 id，仍是 request
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("jsonrpc", "2.0");
        data.put("method", "session/update");
        assertTrue(AcpChannel.isJsonrpcRequest(data));
    }

    // ── isJsonrpcResponse ──────────────────────────────

    @Test
    void isJsonrpcResponse_validResult_returnsTrue() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("jsonrpc", "2.0");
        data.put("id", "1");
        data.put("result", List.of("a", "b"));
        assertTrue(AcpChannel.isJsonrpcResponse(data));
    }

    @Test
    void isJsonrpcResponse_validError_returnsTrue() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("jsonrpc", "2.0");
        data.put("id", "1");
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", -32600);
        err.put("message", "error");
        data.put("error", err);
        assertTrue(AcpChannel.isJsonrpcResponse(data));
    }

    @Test
    void isJsonrpcResponse_missingId_returnsFalse() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("jsonrpc", "2.0");
        data.put("result", "ok");
        assertFalse(AcpChannel.isJsonrpcResponse(data));
    }

    @Test
    void isJsonrpcResponse_emptyId_returnsFalse() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("jsonrpc", "2.0");
        data.put("id", "");
        data.put("result", "ok");
        assertFalse(AcpChannel.isJsonrpcResponse(data));
    }

    @Test
    void isJsonrpcResponse_hasMethod_returnsFalse() {
        // 同时有 method 和 result：按 request 处理
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("jsonrpc", "2.0");
        data.put("id", "1");
        data.put("method", "session/prompt");
        data.put("result", "ok");
        assertFalse(AcpChannel.isJsonrpcResponse(data));
    }

    @Test
    void isJsonrpcResponse_noResultOrError_returnsFalse() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("jsonrpc", "2.0");
        data.put("id", "1");
        assertFalse(AcpChannel.isJsonrpcResponse(data));
    }

    @Test
    void isJsonrpcResponse_wrongVersion_returnsFalse() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("jsonrpc", "1.0");
        data.put("id", "1");
        data.put("result", "ok");
        assertFalse(AcpChannel.isJsonrpcResponse(data));
    }

    // ── extractPromptText ──────────────────────────────

    @Test
    void extractPromptText_promptListOfTextParts_joinsWithNewline() {
        Map<String, Object> params = new LinkedHashMap<>();
        Map<String, Object> part1 = new LinkedHashMap<>();
        part1.put("type", "text");
        part1.put("text", "hello");
        Map<String, Object> part2 = new LinkedHashMap<>();
        part2.put("type", "text");
        part2.put("text", "world");
        params.put("prompt", List.of(part1, part2));
        assertEquals("hello\nworld", AcpChannel.extractPromptText(params));
    }

    @Test
    void extractPromptText_promptListWithNonTextParts_skipsNonText() {
        Map<String, Object> params = new LinkedHashMap<>();
        Map<String, Object> textPart = new LinkedHashMap<>();
        textPart.put("type", "text");
        textPart.put("text", "hello");
        Map<String, Object> filePart = new LinkedHashMap<>();
        filePart.put("type", "file");
        filePart.put("file_id", "fid_123");
        params.put("prompt", List.of(textPart, filePart));
        assertEquals("hello", AcpChannel.extractPromptText(params));
    }

    @Test
    void extractPromptText_promptListWithEmptyText_skipsEmpty() {
        Map<String, Object> params = new LinkedHashMap<>();
        Map<String, Object> part1 = new LinkedHashMap<>();
        part1.put("type", "text");
        part1.put("text", "");
        Map<String, Object> part2 = new LinkedHashMap<>();
        part2.put("type", "text");
        part2.put("text", "world");
        params.put("prompt", List.of(part1, part2));
        assertEquals("world", AcpChannel.extractPromptText(params));
    }

    @Test
    void extractPromptText_noPrompt_fallsBackToContent() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("content", "fallback content");
        assertEquals("fallback content", AcpChannel.extractPromptText(params));
    }

    @Test
    void extractPromptText_noPrompt_fallsBackToQuery() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("query", "fallback query");
        assertEquals("fallback query", AcpChannel.extractPromptText(params));
    }

    @Test
    void extractPromptText_noPrompt_fallsBackToText() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("text", "fallback text");
        assertEquals("fallback text", AcpChannel.extractPromptText(params));
    }

    @Test
    void extractPromptText_contentTakesPrecedenceOverQueryAndText() {
        // AcpChannel 的 fallback 顺序：content → query → text
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("content", "from_content");
        params.put("query", "from_query");
        params.put("text", "from_text");
        assertEquals("from_content", AcpChannel.extractPromptText(params));
    }

    @Test
    void extractPromptText_emptyPromptList_fallsBackToContent() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("prompt", List.of());
        params.put("content", "fallback");
        assertEquals("fallback", AcpChannel.extractPromptText(params));
    }

    @Test
    void extractPromptText_emptyParams_returnsEmpty() {
        assertEquals("", AcpChannel.extractPromptText(new LinkedHashMap<>()));
    }

    @Test
    void extractPromptText_promptListNoTextParts_fallsBackToContent() {
        Map<String, Object> params = new LinkedHashMap<>();
        Map<String, Object> filePart = new LinkedHashMap<>();
        filePart.put("type", "file");
        params.put("prompt", List.of(filePart));
        params.put("content", "fallback");
        assertEquals("fallback", AcpChannel.extractPromptText(params));
    }

    @Test
    void extractPromptText_blankContent_fallsToQuery() {
        // strip 后为空则跳过
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("content", "   ");
        params.put("query", "from_query");
        assertEquals("from_query", AcpChannel.extractPromptText(params));
    }
}
