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
 * 单元测试：{@link AcpGatewayBridge} 的静态方法。
 *
 * <p>对齐 Python {@code acp_connect.AcpGatewayBridge} 中 JSON-RPC 判定与 prompt 提取逻辑。
 * 注意：AcpGatewayBridge.extractPromptText 的 fallback key 顺序与 AcpChannel 不同
 * （text → content → query vs content → query → text）。
 *
 * @since 0.2.0
 */
class AcpGatewayBridgeTest {

    // ── isJsonrpcRequest ───────────────────────────────

    @Test
    void isJsonrpcRequest_validRequest_returnsTrue() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("jsonrpc", "2.0");
        data.put("method", "session/prompt");
        data.put("id", "1");
        assertTrue(AcpGatewayBridge.isJsonrpcRequest(data));
    }

    @Test
    void isJsonrpcRequest_nullData_returnsFalse() {
        assertFalse(AcpGatewayBridge.isJsonrpcRequest(null));
    }

    @Test
    void isJsonrpcRequest_nonMapData_returnsFalse() {
        assertFalse(AcpGatewayBridge.isJsonrpcRequest("not a map"));
    }

    @Test
    void isJsonrpcRequest_missingJsonrpc_returnsFalse() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("method", "session/prompt");
        assertFalse(AcpGatewayBridge.isJsonrpcRequest(data));
    }

    @Test
    void isJsonrpcRequest_wrongVersion_returnsFalse() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("jsonrpc", "1.0");
        data.put("method", "session/prompt");
        assertFalse(AcpGatewayBridge.isJsonrpcRequest(data));
    }

    @Test
    void isJsonrpcRequest_methodNotString_returnsFalse() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("jsonrpc", "2.0");
        data.put("method", 42);
        assertFalse(AcpGatewayBridge.isJsonrpcRequest(data));
    }

    @Test
    void isJsonrpcRequest_missingMethod_returnsFalse() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("jsonrpc", "2.0");
        data.put("id", "1");
        assertFalse(AcpGatewayBridge.isJsonrpcRequest(data));
    }

    @Test
    void isJsonrpcRequest_notificationWithoutId_returnsTrue() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("jsonrpc", "2.0");
        data.put("method", "session/update");
        assertTrue(AcpGatewayBridge.isJsonrpcRequest(data));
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
        assertEquals("hello\nworld", AcpGatewayBridge.extractPromptText(params));
    }

    @Test
    void extractPromptText_promptListWithNonTextParts_skipsNonText() {
        Map<String, Object> params = new LinkedHashMap<>();
        Map<String, Object> textPart = new LinkedHashMap<>();
        textPart.put("type", "text");
        textPart.put("text", "hello");
        Map<String, Object> filePart = new LinkedHashMap<>();
        filePart.put("type", "file");
        params.put("prompt", List.of(textPart, filePart));
        assertEquals("hello", AcpGatewayBridge.extractPromptText(params));
    }

    @Test
    void extractPromptText_noPrompt_fallsBackToTextFirst() {
        // AcpGatewayBridge 的 fallback 顺序：text → content → query
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("text", "from_text");
        params.put("content", "from_content");
        params.put("query", "from_query");
        assertEquals("from_text", AcpGatewayBridge.extractPromptText(params));
    }

    @Test
    void extractPromptText_noText_fallsBackToContent() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("content", "from_content");
        params.put("query", "from_query");
        assertEquals("from_content", AcpGatewayBridge.extractPromptText(params));
    }

    @Test
    void extractPromptText_noTextNoContent_fallsBackToQuery() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("query", "from_query");
        assertEquals("from_query", AcpGatewayBridge.extractPromptText(params));
    }

    @Test
    void extractPromptText_blankText_fallsBackToContent() {
        // strip 后为空则跳过
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("text", "   ");
        params.put("content", "from_content");
        assertEquals("from_content", AcpGatewayBridge.extractPromptText(params));
    }

    @Test
    void extractPromptText_emptyPromptList_fallsBackToText() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("prompt", List.of());
        params.put("text", "fallback");
        assertEquals("fallback", AcpGatewayBridge.extractPromptText(params));
    }

    @Test
    void extractPromptText_emptyParams_returnsEmpty() {
        assertEquals("", AcpGatewayBridge.extractPromptText(new LinkedHashMap<>()));
    }

    @Test
    void extractPromptText_promptListNoTextParts_fallsBackToText() {
        Map<String, Object> params = new LinkedHashMap<>();
        Map<String, Object> filePart = new LinkedHashMap<>();
        filePart.put("type", "file");
        params.put("prompt", List.of(filePart));
        params.put("text", "fallback");
        assertEquals("fallback", AcpGatewayBridge.extractPromptText(params));
    }

    // ── getClientWs / setClientWs ──────────────────────

    @Test
    void getClientWs_defaultNull_returnsNull() {
        AcpGatewayBridge.GatewayRequestContext ctx =
                new AcpGatewayBridge.GatewayRequestContext("rpc1", "sess1");
        assertNull(AcpGatewayBridge.getClientWs(ctx));
    }

    @Test
    void setClientWs_thenGetClientWs_returnsSameObject() {
        AcpGatewayBridge.GatewayRequestContext ctx =
                new AcpGatewayBridge.GatewayRequestContext("rpc1", "sess1");
        Object ws = new Object();
        AcpGatewayBridge.setClientWs(ctx, ws);
        assertSame(ws, AcpGatewayBridge.getClientWs(ctx));
    }
}
