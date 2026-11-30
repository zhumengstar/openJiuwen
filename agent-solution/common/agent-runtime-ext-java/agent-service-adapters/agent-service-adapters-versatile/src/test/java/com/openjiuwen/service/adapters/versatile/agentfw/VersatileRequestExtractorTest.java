/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.versatile.agentfw;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.service.adapters.versatile.autoconfigure.VersatileProperties;
import com.openjiuwen.service.spec.dto.ServeRequest;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests Versatile request extraction rules.
 *
 * @since 2026-06-30
 */
class VersatileRequestExtractorTest {
    @Test
    void buildsRemoteRequestFromMessagesAndMetadata() {
        VersatileProperties properties = new VersatileProperties();
        properties.setUrlTemplate("https://example.test/conversations/{conversation_id}");
        VersatileProperties.Intent intent = new VersatileProperties.Intent();
        intent.setId("i1");
        intent.setName("n1");
        properties.setIntents(List.of(intent));
        properties.getHeadersTemplate().put("Accept", "text/event-stream");
        properties.getForwardHeaderWhitelist().add("x-user-id");

        ServeRequest request = new ServeRequest();
        request.setConversationId("c-1");
        request.setMessages(List.of(Map.of(
                "role", "user",
                "content", Map.of("query", "new question", "intent", "knowledge_qa")
        )));
        request.setMetadata(Map.of(
                "body", Map.of("custom_data", new LinkedHashMap<>(Map.of(
                        "query", "old question",
                        "intent", "old_intent",
                        "city", "Shenzhen"
                ))),
                "headers", Map.of("x-user-id", "u-1", "authorization", "secret"),
                "query", Map.of("workspace_id", "override", "type", "controller")
        ));

        VersatileRequestExtractor.RemoteRequest remote =
                new VersatileRequestExtractor(properties).extract(request);

        assertThat(remote.url()).isEqualTo("https://example.test/conversations/c-1");
        assertThat(remote.headers()).containsEntry("Accept", "text/event-stream")
                .containsEntry("x-user-id", "u-1")
                .doesNotContainKey("authorization");
        assertThat(remote.params()).containsEntry("workspace_id", "override")
                .containsEntry("type", "controller");
        @SuppressWarnings("unchecked")
        Map<String, Object> inputs = (Map<String, Object>) remote.body().get("inputs");
        assertThat(inputs).containsEntry("query", "new question")
                .containsEntry("intent", "knowledge_qa")
                .containsKey("intents")
                .containsKey("messages");
        assertThat(remote.body()).containsEntry("query", "old question")
                .containsEntry("intent", "old_intent")
                .containsEntry("city", "Shenzhen");
        assertThat(remote.body()).doesNotContainKey("custom_data");
    }

    @Test
    void buildsRemoteRequestFromJsonStringContent() {
        VersatileProperties properties = new VersatileProperties();
        properties.setUrlTemplate("https://example.test/default/{conversation_id}");
        VersatileProperties.Intent intent = new VersatileProperties.Intent();
        intent.setId("i1");
        intent.setName("n1");
        properties.setIntents(List.of(intent));

        ServeRequest request = new ServeRequest();
        request.setConversationId("c-2");
        request.setMessages(List.of(Map.of(
                "role", "user",
                "content", "{\"query\":\"book hotel\",\"intent\":\"booking\"}"
        )));
        request.setMetadata(Map.of("body", Map.of("custom_data", Map.of("city", "Shanghai"))));

        VersatileRequestExtractor.RemoteRequest remote =
                new VersatileRequestExtractor(properties).extract(request);

        assertThat(remote.url()).isEqualTo("https://example.test/default/c-2");
        @SuppressWarnings("unchecked")
        Map<String, Object> inputs = (Map<String, Object>) remote.body().get("inputs");
        assertThat(inputs).containsEntry("query", "book hotel")
                .containsEntry("intent", "booking")
                .containsKey("intents")
                .containsKey("messages");
        assertThat(remote.body()).containsEntry("city", "Shanghai");
        assertThat(remote.body()).doesNotContainKeys("query", "intent", "custom_data");
    }

    @Test
    void rejectsBlankUrlTemplate() {
        VersatileProperties properties = new VersatileProperties();
        properties.getMessages().setRequired(false);

        ServeRequest request = new ServeRequest();
        request.setMessages(List.of());

        assertThatThrownBy(() -> new VersatileRequestExtractor(properties).extract(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("openjiuwen.service.versatile.url-template must not be blank");
    }

    @Test
    void usesLastUserQueryFallbackWithoutReadingQueryFromCustomData() {
        VersatileProperties properties = new VersatileProperties();
        properties.setUrlTemplate("https://example.test/default/{conversation_id}");
        VersatileProperties.Intent intent = new VersatileProperties.Intent();
        intent.setId("i1");
        intent.setName("n1");
        properties.setIntents(List.of(intent));

        ServeRequest request = new ServeRequest();
        request.setConversationId("c-3");
        request.setMessages(List.of(Map.of("role", "user", "content", "plain question")));
        request.setMetadata(Map.of("body", Map.of("custom_data", Map.of(
                "query", "custom query",
                "city", "Beijing"
        )), "query", Map.of("channel", "web")));

        VersatileRequestExtractor.RemoteRequest remote =
                new VersatileRequestExtractor(properties).extract(request);

        @SuppressWarnings("unchecked")
        Map<String, Object> inputs = (Map<String, Object>) remote.body().get("inputs");
        assertThat(inputs).containsEntry("query", "plain question")
                .containsKey("intents")
                .containsKey("messages");
        assertThat(remote.body()).containsEntry("query", "custom query")
                .containsEntry("city", "Beijing")
                .doesNotContainKeys("intent", "custom_data");
        assertThat(remote.params()).containsEntry("channel", "web");
    }

    @Test
    void headersTemplateOverridesForwardedHeadersWithSameName() {
        VersatileProperties properties = new VersatileProperties();
        properties.setUrlTemplate("https://example.test/default/{conversation_id}");
        VersatileProperties.Intent intent = new VersatileProperties.Intent();
        intent.setId("i1");
        intent.setName("n1");
        properties.setIntents(List.of(intent));
        properties.getHeadersTemplate().put("x-user-id", "static-user");
        properties.getHeadersTemplate().put("Accept", "text/event-stream");
        properties.getForwardHeaderWhitelist().add("x-user-id");

        ServeRequest request = new ServeRequest();
        request.setConversationId("c-4");
        request.setMessages(List.of(Map.of("role", "user", "content", Map.of("query", "q"))));
        request.setMetadata(Map.of(
                "body", Map.of("custom_data", Map.of()),
                "headers", Map.of("x-user-id", "runtime-user")
        ));

        VersatileRequestExtractor.RemoteRequest remote =
                new VersatileRequestExtractor(properties).extract(request);

        assertThat(remote.headers()).containsEntry("x-user-id", "static-user")
                .containsEntry("Accept", "text/event-stream");
    }

    @Test
    void serializesConfiguredIntentsAsJsonArrayString() {
        VersatileProperties properties = new VersatileProperties();
        properties.setUrlTemplate("https://example.test/{conversation_id}");
        VersatileProperties.Intent hotel = new VersatileProperties.Intent();
        hotel.setId("intent_L1_hotel");
        hotel.setName("酒店");
        VersatileProperties.Intent flight = new VersatileProperties.Intent();
        flight.setId("intent_L1_flight");
        flight.setName("机票");
        properties.setIntents(List.of(hotel, flight));

        ServeRequest request = new ServeRequest();
        request.setConversationId("c-1");
        request.setMessages(List.of(Map.of("role", "user", "content", "订酒店")));

        VersatileRequestExtractor.RemoteRequest remote =
                new VersatileRequestExtractor(properties).extract(request);

        @SuppressWarnings("unchecked")
        Map<String, Object> inputs = (Map<String, Object>) remote.body().get("inputs");
        assertThat(inputs).containsKey("intents");
        assertThat(inputs.get("intents")).asString()
                .contains("\"id\":\"intent_L1_hotel\"")
                .contains("\"name\":\"酒店\"")
                .contains("\"id\":\"intent_L1_flight\"")
                .contains("\"name\":\"机票\"");
    }

    @Test
    void fallsBackToLegacyModeWhenIntentsNotConfigured() {
        VersatileProperties properties = new VersatileProperties();
        properties.setUrlTemplate("https://example.test/{conversation_id}");

        ServeRequest request = new ServeRequest();
        request.setConversationId("c-1");
        request.setMessages(List.of(Map.of("role", "user", "content", "订酒店")));

        VersatileRequestExtractor.RemoteRequest remote =
                new VersatileRequestExtractor(properties).extract(request);

        @SuppressWarnings("unchecked")
        Map<String, Object> inputs = (Map<String, Object>) remote.body().get("inputs");
        assertThat(inputs).isNotNull();
        assertThat(inputs).containsEntry("query", "订酒店");
        assertThat(inputs).doesNotContainKeys("intents", "messages");
    }

    @Test
    void rejectsIntentWithBlankIdOrName() {
        VersatileProperties properties = new VersatileProperties();
        properties.setUrlTemplate("https://example.test/{conversation_id}");
        VersatileProperties.Intent bad = new VersatileProperties.Intent();
        bad.setId("");
        bad.setName("酒店");
        properties.setIntents(List.of(bad));

        ServeRequest request = new ServeRequest();
        request.setConversationId("c-1");
        request.setMessages(List.of(Map.of("role", "user", "content", "q")));

        assertThatThrownBy(() -> new VersatileRequestExtractor(properties).extract(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("VERSATILE_INTENT_CONFIG_MISSING");
    }

    @Test
    void serializesServeRequestMessagesAsJsonArrayString() {
        VersatileProperties properties = new VersatileProperties();
        properties.setUrlTemplate("https://example.test/{conversation_id}");
        VersatileProperties.Intent intent = new VersatileProperties.Intent();
        intent.setId("i1");
        intent.setName("n1");
        properties.setIntents(List.of(intent));

        ServeRequest request = new ServeRequest();
        request.setConversationId("c-1");
        request.setMessages(List.of(
                Map.of("role", "user", "content", "订酒店"),
                Map.of("role", "assistant", "content", "好的")
        ));

        VersatileRequestExtractor.RemoteRequest remote =
                new VersatileRequestExtractor(properties).extract(request);

        @SuppressWarnings("unchecked")
        Map<String, Object> inputs = (Map<String, Object>) remote.body().get("inputs");
        assertThat(inputs.get("messages")).asString()
                .contains("\"role\":\"user\"")
                .contains("\"content\":\"订酒店\"")
                .contains("\"role\":\"assistant\"")
                .contains("\"content\":\"好的\"");
    }

    @Test
    void rejectsEmptyMessagesWhenRequired() {
        VersatileProperties properties = new VersatileProperties();
        properties.setUrlTemplate("https://example.test/{conversation_id}");
        VersatileProperties.Intent intent = new VersatileProperties.Intent();
        intent.setId("i1");
        intent.setName("n1");
        properties.setIntents(List.of(intent));
        properties.getMessages().setRequired(true);

        ServeRequest request = new ServeRequest();
        request.setConversationId("c-1");
        request.setMessages(List.of());

        assertThatThrownBy(() -> new VersatileRequestExtractor(properties).extract(request))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("VERSATILE_INTENT_INPUT_MISSING");
    }

    @Test
    void skipsMessagesArrayWhenNotRequiredAndAbsent() {
        VersatileProperties properties = new VersatileProperties();
        properties.setUrlTemplate("https://example.test/{conversation_id}");
        VersatileProperties.Intent intent = new VersatileProperties.Intent();
        intent.setId("i1");
        intent.setName("n1");
        properties.setIntents(List.of(intent));
        properties.getMessages().setRequired(false);

        ServeRequest request = new ServeRequest();
        request.setConversationId("c-1");
        request.setMessages(List.of());

        VersatileRequestExtractor.RemoteRequest remote =
                new VersatileRequestExtractor(properties).extract(request);

        @SuppressWarnings("unchecked")
        Map<String, Object> inputs = (Map<String, Object>) remote.body().get("inputs");
        assertThat(inputs).doesNotContainKey("messages");
    }

    @Test
    void replacesAgentIdPlaceholderInUrlTemplate() {
        VersatileProperties properties = new VersatileProperties();
        properties.setUrlTemplate("https://example.test/agents/{agent_id}/conversations/{conversation_id}");

        ServeRequest request = new ServeRequest();
        request.setConversationId("c-1");
        request.setMessages(List.of(Map.of("role", "user", "content", "q")));
        request.setMetadata(Map.of("agent_id", "agent_card_L2_hotel"));

        VersatileRequestExtractor.RemoteRequest remote =
                new VersatileRequestExtractor(properties).extract(request);

        assertThat(remote.url()).isEqualTo("https://example.test/agents/agent_card_L2_hotel/conversations/c-1");
    }

    @Test
    void replacesAgentIdPlaceholderWithEmptyWhenAbsent() {
        VersatileProperties properties = new VersatileProperties();
        properties.setUrlTemplate("https://example.test/agents/{agent_id}/conversations/{conversation_id}");

        ServeRequest request = new ServeRequest();
        request.setConversationId("c-1");
        request.setMessages(List.of(Map.of("role", "user", "content", "q")));
        request.setMetadata(new LinkedHashMap<>());

        VersatileRequestExtractor.RemoteRequest remote =
                new VersatileRequestExtractor(properties).extract(request);

        assertThat(remote.url()).isEqualTo("https://example.test/agents//conversations/c-1");
    }

    @Test
    void prefixesConversationIdWithAgentIdWhenEnabled() {
        VersatileProperties properties = new VersatileProperties();
        properties.setUrlTemplate("https://example.test/conversations/{conversation_id}");
        properties.setConversationIdPrefixAgentId(true);
        properties.setAgentId("agent_card_l1");

        ServeRequest request = new ServeRequest();
        request.setConversationId("c-1");
        request.setMessages(List.of(Map.of("role", "user", "content", "q")));
        request.setMetadata(new LinkedHashMap<>());

        VersatileRequestExtractor.RemoteRequest remote =
                new VersatileRequestExtractor(properties).extract(request);

        assertThat(remote.url()).isEqualTo("https://example.test/conversations/agent_card_l1-c-1");
    }

    @Test
    void leavesConversationIdUnchangedWhenPrefixDisabled() {
        VersatileProperties properties = new VersatileProperties();
        properties.setUrlTemplate("https://example.test/conversations/{conversation_id}");

        ServeRequest request = new ServeRequest();
        request.setConversationId("c-1");
        request.setMessages(List.of(Map.of("role", "user", "content", "q")));
        request.setMetadata(new LinkedHashMap<>());

        VersatileRequestExtractor.RemoteRequest remote =
                new VersatileRequestExtractor(properties).extract(request);

        assertThat(remote.url()).isEqualTo("https://example.test/conversations/c-1");
    }

    @Test
    void doesNotDoublePrefixAlreadyPrefixedConversationId() {
        VersatileProperties properties = new VersatileProperties();
        properties.setUrlTemplate("https://example.test/conversations/{conversation_id}");
        properties.setConversationIdPrefixAgentId(true);
        properties.setAgentId("agent_card_l1");

        ServeRequest request = new ServeRequest();
        request.setConversationId("agent_card_l1-c-1");
        request.setMessages(List.of(Map.of("role", "user", "content", "q")));
        request.setMetadata(new LinkedHashMap<>());

        VersatileRequestExtractor.RemoteRequest remote =
                new VersatileRequestExtractor(properties).extract(request);

        assertThat(remote.url()).isEqualTo("https://example.test/conversations/agent_card_l1-c-1");
    }

    @Test
    void leavesBlankConversationIdUnchangedWhenPrefixEnabled() {
        VersatileProperties properties = new VersatileProperties();
        properties.setUrlTemplate("https://example.test/conversations/{conversation_id}");
        properties.setConversationIdPrefixAgentId(true);
        properties.setAgentId("agent_card_l1");

        ServeRequest request = new ServeRequest();
        request.setMessages(List.of(Map.of("role", "user", "content", "q")));
        request.setMetadata(new LinkedHashMap<>());

        VersatileRequestExtractor.RemoteRequest remote =
                new VersatileRequestExtractor(properties).extract(request);

        assertThat(remote.url()).isEqualTo("https://example.test/conversations/");
    }

    @Test
    void leavesConversationIdUnchangedWhenAgentIdBlankEvenIfEnabled() {
        VersatileProperties properties = new VersatileProperties();
        properties.setUrlTemplate("https://example.test/conversations/{conversation_id}");
        properties.setConversationIdPrefixAgentId(true);

        ServeRequest request = new ServeRequest();
        request.setConversationId("c-1");
        request.setMessages(List.of(Map.of("role", "user", "content", "q")));
        request.setMetadata(new LinkedHashMap<>());

        VersatileRequestExtractor.RemoteRequest remote =
                new VersatileRequestExtractor(properties).extract(request);

        assertThat(remote.url()).isEqualTo("https://example.test/conversations/c-1");
    }

    @Test
    void leavesUrlWithoutAgentIdPlaceholderUnchangedWhenAgentIdPresent() {
        VersatileProperties properties = new VersatileProperties();
        properties.setUrlTemplate("https://example.test/conversations/{conversation_id}");

        ServeRequest request = new ServeRequest();
        request.setConversationId("c-1");
        request.setMessages(List.of(Map.of("role", "user", "content", "q")));
        request.setMetadata(Map.of("agent_id", "agent_card_L2_hotel"));

        VersatileRequestExtractor.RemoteRequest remote =
                new VersatileRequestExtractor(properties).extract(request);

        assertThat(remote.url()).isEqualTo("https://example.test/conversations/c-1");
    }

    @Test
    void fillsResumeRequestTemplateFromMetadataWhenConfigured() {
        VersatileProperties properties = new VersatileProperties();
        properties.setUrlTemplate("https://example.test/{conversation_id}");
        VersatileProperties.Intent intent = new VersatileProperties.Intent();
        intent.setId("i1");
        intent.setName("n1");
        properties.setIntents(List.of(intent));

        VersatileProperties.ResumeRequestTemplate template = new VersatileProperties.ResumeRequestTemplate();
        Map<String, Object> inputs = new LinkedHashMap<>();
        inputs.put("resume_token", "{resume_token}");
        inputs.put("user_response", "{user_response}");
        template.getBody().put("inputs", inputs);
        properties.getInterrupt().setResumeRequestTemplate(template);

        ServeRequest request = new ServeRequest();
        request.setConversationId("c-1");
        request.setMessages(List.of(Map.of("role", "user", "content", "上海 今晚")));
        request.setMetadata(Map.of(
                "body", Map.of(
                        "resume_token", "tok-123",
                        "user_response", "上海 今晚"
                )
        ));

        VersatileRequestExtractor.RemoteRequest remote =
                new VersatileRequestExtractor(properties).extract(request);

        @SuppressWarnings("unchecked")
        Map<String, Object> bodyInputs = (Map<String, Object>) remote.body().get("inputs");
        assertThat(bodyInputs).containsEntry("resume_token", "tok-123")
                .containsEntry("user_response", "上海 今晚")
                .doesNotContainKey("query")
                .doesNotContainKey("intent")
                .doesNotContainKey("intents")
                .doesNotContainKey("messages");
    }
}
