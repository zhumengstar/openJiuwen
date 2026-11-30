/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.handler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 附件 manifest 装饰逻辑测试：run_context.request_parts → query manifest。
 */
class EdpaAttachmentManifestsTest {
    private static final String RAW_TEXT = "raw-attachment-payload-1.0.0";
    private static final String RAW_BASE64 =
            Base64.getEncoder().encodeToString(RAW_TEXT.getBytes(StandardCharsets.UTF_8));
    private static final String URL_VALUE = "https://example.com/attachments/id-card.png";

    /**
     * 构造带附件的 inputs（模拟 runtime buildInputs 的产物形态）。
     *
     * @return 带 query 与 run_context.request_parts 的 inputs
     */
    private static Map<String, Object> inputsWithAttachments() {
        Map<String, Object> rawPart = new LinkedHashMap<>();
        rawPart.put("kind", "raw");
        rawPart.put("bytesBase64", RAW_BASE64);
        rawPart.put("byteSize", RAW_TEXT.getBytes(StandardCharsets.UTF_8).length);
        rawPart.put("filename", "note.txt");
        rawPart.put("mediaType", "text/plain");

        Map<String, Object> urlPart = new LinkedHashMap<>();
        urlPart.put("kind", "url");
        urlPart.put("url", URL_VALUE);
        urlPart.put("filename", "id-card.png");
        urlPart.put("mediaType", "image/png");

        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("query", "请分析我上传的附件并给出结论");
        inputs.put("run_context", Map.of("request_parts", List.of(rawPart, urlPart)));
        return inputs;
    }

    @Test
    void decorateInputsAppendsManifestWithAttachmentRef() {
        Map<String, Object> inputs = inputsWithAttachments();

        EdpaAttachmentManifests.decorateInputs(inputs);

        String query = assertInstanceOf(String.class, inputs.get("query"));
        assertThat(query).startsWith("请分析我上传的附件并给出结论");
        assertThat(query).contains("[ATTACHMENTS]");
        assertThat(query).contains("attachmentRef");
        assertThat(query).contains("note.txt").contains("id-card.png").contains(URL_VALUE);
        assertThat(query).contains("请勿填写 bytesBase64");
        assertThat(query).as("raw base64 must NEVER enter the query").doesNotContain(RAW_BASE64);
    }

    @Test
    void decorateInputsIsNoopWithoutRequestParts() {
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("query", "普通文本问题");

        EdpaAttachmentManifests.decorateInputs(inputs);

        assertThat(inputs.get("query")).isEqualTo("普通文本问题");
    }

    @Test
    void decorateInputsToleratesNullQuery() {
        Map<String, Object> inputs = inputsWithAttachments();
        inputs.remove("query");

        EdpaAttachmentManifests.decorateInputs(inputs);

        String query = assertInstanceOf(String.class, inputs.get("query"));
        assertThat(query).startsWith("\n\n[ATTACHMENTS]");
    }

    @Test
    void decorateInputsSkipsNonStringQuery() {
        Map<String, Object> inputs = inputsWithAttachments();
        Object interactiveInput = new Object();
        inputs.put("query", interactiveInput);

        EdpaAttachmentManifests.decorateInputs(inputs);

        assertThat(inputs.get("query")).isSameAs(interactiveInput);
    }

    @Test
    void decorateInputsHandlesEmptyRequestParts() {
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("query", "普通文本问题");
        inputs.put("run_context", Map.of("request_parts", List.of()));

        EdpaAttachmentManifests.decorateInputs(inputs);

        assertThat(inputs.get("query")).isEqualTo("普通文本问题");
    }
}
