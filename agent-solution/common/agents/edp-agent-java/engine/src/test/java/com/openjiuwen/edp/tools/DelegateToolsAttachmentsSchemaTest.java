/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * 验证 call_versatile / call_subagent 工具 schema 声明 attachments 参数，
 * 使 LLM 能够把用户附件传递给委托 Rail。
 */
class DelegateToolsAttachmentsSchemaTest {
    @Test
    void callVersatileSchemaDeclaresAttachments() {
        Map<String, Object> schema = CallVersatileTool.build().getCard().getInputParams();
        Map<String, Object> properties = assertInstanceOf(Map.class, schema.get("properties"));
        Map<String, Object> attachments = assertInstanceOf(Map.class, properties.get("attachments"));
        assertThat(attachments).isNotNull();
        assertThat(attachments).containsEntry("type", "array");
        Map<String, Object> items = assertInstanceOf(Map.class, attachments.get("items"));
        assertThat(items).containsEntry("type", "object");
        Map<String, Object> itemProps = assertInstanceOf(Map.class, items.get("properties"));
        assertThat(itemProps).containsKeys("kind", "attachmentRef", "filename", "mediaType", "url", "bytesBase64",
                "data");
    }

    @Test
    void callSubagentSchemaDeclaresAttachments() {
        Map<String, Object> schema = CallSubagentTool.build().getCard().getInputParams();
        Map<String, Object> properties = assertInstanceOf(Map.class, schema.get("properties"));
        Map<String, Object> attachments = assertInstanceOf(Map.class, properties.get("attachments"));
        assertThat(attachments).isNotNull();
        assertThat(attachments).containsEntry("type", "array");
        Map<String, Object> items = assertInstanceOf(Map.class, attachments.get("items"));
        assertThat(items).containsEntry("type", "object");
        Map<String, Object> itemProps = assertInstanceOf(Map.class, items.get("properties"));
        assertThat(itemProps).containsKeys("kind", "attachmentRef", "filename", "mediaType", "url", "bytesBase64",
                "data");
    }
}
