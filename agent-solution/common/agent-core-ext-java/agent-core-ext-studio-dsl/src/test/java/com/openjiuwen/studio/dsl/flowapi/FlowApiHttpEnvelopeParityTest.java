/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowapi;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Python {@code RestFulAPI._format_response} + {@code FlowApi._format_api_outputs}
 * parity: HTTP body that is already a plugin envelope must expose inner
 * {@code data} fields (e.g. {@code SSTANDARDANSWER}) at {@code userFields} top
 * level — not nested under a second {@code data} key after {@code putAll}.
 *
 * @since 0.1.3
 */
class FlowApiHttpEnvelopeParityTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static FlowApiEngine engineWithResponseSchema() {
        final FlowApiEngine engine = new FlowApiEngine("node_xiaoi");
        engine.init(Map.of(
                "response",
                List.of(
                        Map.of("name", "SSTANDARDANSWER", "type", "string"),
                        Map.of("name", "SSTANDARDQUESTION", "type", "string"))));
        return engine;
    }

    private static String toJson(final Map<String, Object> value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void pluginEnvelopeBodyPeelsInnerDataOntoUserFields() {
        final Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("SSTANDARDANSWER", "标准答");
        inner.put("SSTANDARDQUESTION", "标准问");
        final Map<String, Object> bodyEnvelope = new LinkedHashMap<>();
        bodyEnvelope.put("errCode", 0);
        bodyEnvelope.put("errMessage", "success");
        bodyEnvelope.put("data", inner);

        final FlowApiEngine engine = engineWithResponseSchema();
        final Map<String, Object> envelope =
                FlowApiHttpEnvelope.fromHttpBody(200, toJson(bodyEnvelope));
        final Map<String, Object> userFields =
                engine.formatApiOutputs(envelope, true);

        assertThat(userFields)
                .containsEntry("SSTANDARDANSWER", "标准答")
                .containsEntry("SSTANDARDQUESTION", "标准问")
                .doesNotContainKey("raw_output")
                .doesNotContainKey("statusCode");
        assertThat(userFields.get("data")).isNull();
    }

    @Test
    void flatJsonBodyKeepsFieldsAndHttpMeta() {
        final Map<String, Object> flat = new LinkedHashMap<>();
        flat.put("SSTANDARDANSWER", "答");
        flat.put("SSTANDARDQUESTION", "问");

        final FlowApiEngine engine = engineWithResponseSchema();
        final Map<String, Object> envelope =
                FlowApiHttpEnvelope.fromHttpBody(200, toJson(flat));
        final Map<String, Object> userFields =
                engine.formatApiOutputs(envelope, true);

        assertThat(userFields)
                .containsEntry("SSTANDARDANSWER", "答")
                .containsEntry("SSTANDARDQUESTION", "问")
                .containsEntry("statusCode", 200)
                .containsKey(FlowApiEngine.OLD_IR_PLUGIN_RESPONSE);
    }

    @Test
    void hasPluginResultEnvelopeRequiresAllThreeKeys() {
        assertThat(FlowApiHttpEnvelope.hasPluginResultEnvelope(null))
                .isFalse();
        assertThat(FlowApiHttpEnvelope.hasPluginResultEnvelope(Map.of()))
                .isFalse();
        assertThat(FlowApiHttpEnvelope.hasPluginResultEnvelope(
                Map.of("errCode", 0))).isFalse();
        assertThat(FlowApiHttpEnvelope.hasPluginResultEnvelope(
                Map.of(
                        "errCode", 0,
                        "errMessage", "ok",
                        "data", Map.of("k", "v")))).isTrue();
    }

    @Test
    void nonJsonBodyStaysUnderRawOutput() {
        final FlowApiEngine engine = new FlowApiEngine("node_http");
        engine.init(Map.of());
        final Map<String, Object> envelope =
                FlowApiHttpEnvelope.fromHttpBody(200, "not-json");
        final Map<String, Object> userFields =
                engine.formatApiOutputs(envelope, true);
        assertThat(userFields)
                .containsEntry(FlowApiEngine.OLD_IR_PLUGIN_RESPONSE, "not-json")
                .containsEntry("statusCode", 200);
    }
}
