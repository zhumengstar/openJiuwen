/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.im_pipeline;

import static org.junit.jupiter.api.Assertions.*;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.common.schema.Message;

/**
 * 单元测试：{@link IMOutboundPipeline} 的包级静态方法。
 *
 * <p>对齐 Python {@code im_outbound.py} 中 {@code _extract_content} 和 {@code _is_personal_action_reply}。
 *
 * @since 0.2.0
 */
class IMOutboundPipelineTest {

    // ── extractContent ─────────────────────────────────

    @Test
    void extractContent_stringContent_returnsStripped() {
        Message msg = new Message();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", "  hello world  ");
        msg.setPayload(payload);
        assertEquals("hello world", IMOutboundPipeline.extractContent(msg));
    }

    @Test
    void extractContent_mapContentWithOutput_returnsOutput() {
        Message msg = new Message();
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("output", "from output key");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", inner);
        msg.setPayload(payload);
        assertEquals("from output key", IMOutboundPipeline.extractContent(msg));
    }

    @Test
    void extractContent_mapContentWithText_returnsText() {
        Message msg = new Message();
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("text", "from text key");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", inner);
        msg.setPayload(payload);
        assertEquals("from text key", IMOutboundPipeline.extractContent(msg));
    }

    @Test
    void extractContent_mapContentWithMessage_returnsMessage() {
        Message msg = new Message();
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("message", "from message key");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", inner);
        msg.setPayload(payload);
        assertEquals("from message key", IMOutboundPipeline.extractContent(msg));
    }

    @Test
    void extractContent_mapContentFallbackOrder_outputFirst() {
        // 优先级：output → text → message
        Message msg = new Message();
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("output", "from_output");
        inner.put("text", "from_text");
        inner.put("message", "from_message");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", inner);
        msg.setPayload(payload);
        assertEquals("from_output", IMOutboundPipeline.extractContent(msg));
    }

    @Test
    void extractContent_nullContent_returnsEmpty() {
        Message msg = new Message();
        Map<String, Object> payload = new LinkedHashMap<>();
        msg.setPayload(payload);
        assertEquals("", IMOutboundPipeline.extractContent(msg));
    }

    @Test
    void extractContent_nullPayload_returnsEmpty() {
        Message msg = new Message();
        assertEquals("", IMOutboundPipeline.extractContent(msg));
    }

    @Test
    void extractContent_nonStringNonMapContent_returnsStringified() {
        Message msg = new Message();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("content", 42);
        msg.setPayload(payload);
        assertEquals("42", IMOutboundPipeline.extractContent(msg));
    }

    // ── isPersonalActionReply ──────────────────────────

    @Test
    void isPersonalActionReply_contains待办_returnsTrue() {
        assertTrue(IMOutboundPipeline.isPersonalActionReply("这是一个待办事项"));
    }

    @Test
    void isPersonalActionReply_contains提醒_returnsTrue() {
        assertTrue(IMOutboundPipeline.isPersonalActionReply("提醒你开会"));
    }

    @Test
    void isPersonalActionReply_contains定时_returnsTrue() {
        assertTrue(IMOutboundPipeline.isPersonalActionReply("定时发送消息"));
    }

    @Test
    void isPersonalActionReply_contains日程_returnsTrue() {
        assertTrue(IMOutboundPipeline.isPersonalActionReply("查看日程安排"));
    }

    @Test
    void isPersonalActionReply_contains会议_returnsTrue() {
        assertTrue(IMOutboundPipeline.isPersonalActionReply("会议提醒"));
    }

    @Test
    void isPersonalActionReply_contains行程_returnsTrue() {
        assertTrue(IMOutboundPipeline.isPersonalActionReply("行程规划"));
    }

    @Test
    void isPersonalActionReply_contains安排_returnsTrue() {
        assertTrue(IMOutboundPipeline.isPersonalActionReply("安排好了"));
    }

    @Test
    void isPersonalActionReply_contains记下了_returnsTrue() {
        assertTrue(IMOutboundPipeline.isPersonalActionReply("我记下了"));
    }

    @Test
    void isPersonalActionReply_contains记住了_returnsTrue() {
        assertTrue(IMOutboundPipeline.isPersonalActionReply("记住了这件事"));
    }

    @Test
    void isPersonalActionReply_noKeywords_returnsFalse() {
        assertFalse(IMOutboundPipeline.isPersonalActionReply("你好，今天天气不错"));
    }

    @Test
    void isPersonalActionReply_null_returnsFalse() {
        assertFalse(IMOutboundPipeline.isPersonalActionReply(null));
    }

    @Test
    void isPersonalActionReply_empty_returnsFalse() {
        assertFalse(IMOutboundPipeline.isPersonalActionReply(""));
    }

    @Test
    void isPersonalActionReply_whitespaceOnly_returnsFalse() {
        // 去掉所有空格后为空
        assertFalse(IMOutboundPipeline.isPersonalActionReply("   \n\t  "));
    }

    @Test
    void isPersonalActionReply_keywordWithWhitespace_returnsTrue() {
        // 去空格后仍包含关键词
        assertTrue(IMOutboundPipeline.isPersonalActionReply("待  办"));
    }
}
