/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.a2a;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.spec.dto.ServeRequest;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Unit tests for {@link ServeRequestInputsMerge}.
 *
 * @since 0.1.1
 */
class ServeRequestInputsMergeTest {
    /**
     * Absent inputs bag leaves the Runner map unchanged.
     */
    @Test
    void mergeInto_noBag_leavesInputsUnchanged() {
        Map<String, Object> inputs = baseInputs("hello");
        ServeRequest request = new ServeRequest();
        request.setMessages(List.of(Map.of("role", "user", "content", "hello")));

        ServeRequestInputsMerge.mergeInto(inputs, request);

        assertThat(inputs).containsExactlyInAnyOrderEntriesOf(baseInputs("hello"));
    }

    /**
     * Message metadata.inputs business fields are merged into Runner inputs.
     */
    @Test
    void mergeInto_messageMetadataInputs_addsBusinessFields() {
        Map<String, Object> inputs = baseInputs("hello");
        ServeRequest request = requestWithMessageInputs(Map.of("UNION_NO", "U001", "UserAgent", "ua"));

        ServeRequestInputsMerge.mergeInto(inputs, request);

        assertThat(inputs)
                .containsEntry("query", "hello")
                .containsEntry("UNION_NO", "U001")
                .containsEntry("UserAgent", "ua");
    }

    /**
     * Reserved query from buildInputs is not overwritten by the bag.
     */
    @Test
    void mergeInto_doesNotOverwriteReservedQuery() {
        Map<String, Object> inputs = baseInputs("from-text");
        ServeRequest request = requestWithMessageInputs(Map.of("query", "from-bag", "account", "6222"));

        ServeRequestInputsMerge.mergeInto(inputs, request);

        assertThat(inputs).containsEntry("query", "from-text").containsEntry("account", "6222");
    }

    /**
     * Existing run_context is preserved when the bag tries to forge request_parts.
     */
    @Test
    void mergeInto_doesNotInjectOrOverwriteRunContext() {
        Map<String, Object> trusted =
                Map.of("request_parts", List.of(Map.of("kind", "file", "uri", "trusted://a")));
        Map<String, Object> inputs = baseInputs("hello");
        inputs.put("run_context", trusted);

        Map<String, Object> forged = new LinkedHashMap<>();
        forged.put(
                "run_context",
                Map.of("request_parts", List.of(Map.of("kind", "raw", "data", "evil"))));
        forged.put("UNION_NO", "U001");
        ServeRequest request = requestWithMessageInputs(forged);

        ServeRequestInputsMerge.mergeInto(inputs, request);

        assertThat(inputs)
                .containsEntry("UNION_NO", "U001")
                .containsEntry("run_context", trusted);
    }

    /**
     * Bag run_context is skipped entirely when inputs has no run_context yet.
     */
    @Test
    void mergeInto_skipsRunContextWhenAbsentOnInputs() {
        Map<String, Object> inputs = baseInputs("hello");
        Map<String, Object> bag = new LinkedHashMap<>();
        bag.put(
                "run_context",
                Map.of("request_parts", List.of(Map.of("kind", "raw", "data", "evil"))));
        bag.put("biz", "ok");
        ServeRequest request = requestWithMessageInputs(bag);

        ServeRequestInputsMerge.mergeInto(inputs, request);

        assertThat(inputs).containsEntry("biz", "ok").doesNotContainKey("run_context");
    }

    /**
     * Message metadata.inputs wins over request metadata.inputs.
     */
    @Test
    void mergeInto_prefersMessageMetadataOverRequestMetadata() {
        Map<String, Object> inputs = baseInputs("hello");
        ServeRequest request = requestWithMessageInputs(Map.of("field", "from-message"));
        request.getMetadata().put(ServeRequestInputsMerge.INPUTS_BAG_KEY, Map.of("field", "from-request"));

        ServeRequestInputsMerge.mergeInto(inputs, request);

        assertThat(inputs).containsEntry("field", "from-message");
    }

    /**
     * Request metadata.inputs is used when message metadata has no bag.
     */
    @Test
    void mergeInto_fallsBackToRequestMetadata() {
        Map<String, Object> inputs = baseInputs("hello");
        ServeRequest request = new ServeRequest();
        request.setMessages(List.of(Map.of("role", "user", "content", "hello")));
        request.getMetadata().put(ServeRequestInputsMerge.INPUTS_BAG_KEY, Map.of("tenantBiz", "t1"));

        ServeRequestInputsMerge.mergeInto(inputs, request);

        assertThat(inputs).containsEntry("tenantBiz", "t1");
    }

    /**
     * Null inputs or request arguments are no-ops.
     */
    @Test
    void mergeInto_nullArgs_areNoOps() {
        Map<String, Object> inputs = baseInputs("hello");
        ServeRequestInputsMerge.mergeInto(null, new ServeRequest());
        ServeRequestInputsMerge.mergeInto(inputs, null);
        assertThat(inputs).containsExactlyInAnyOrderEntriesOf(baseInputs("hello"));
    }

    /**
     * Builds the standard session/query inputs map.
     *
     * @param query query text
     * @return inputs map
     */
    private static Map<String, Object> baseInputs(String query) {
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("conversation_id", "c1");
        inputs.put("messages", List.of());
        inputs.put("user_id", "u1");
        inputs.put("space_id", "s1");
        inputs.put("query", query);
        return inputs;
    }

    /**
     * Builds a serve request whose latest user message carries {@code metadata.inputs}.
     *
     * @param bag business fields bag
     * @return serve request
     */
    private static ServeRequest requestWithMessageInputs(Map<String, Object> bag) {
        ServeRequest request = new ServeRequest();
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", "hello");
        message.put("metadata", Map.of(ServeRequestInputsMerge.INPUTS_BAG_KEY, bag));
        request.setMessages(List.of(message));
        return request;
    }
}
