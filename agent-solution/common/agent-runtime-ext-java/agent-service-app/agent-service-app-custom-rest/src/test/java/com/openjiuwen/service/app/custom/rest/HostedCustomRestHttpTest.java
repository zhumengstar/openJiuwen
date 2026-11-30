/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.custom.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.app.hosting.HostedRuntimeCatalog;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.MessageSendParams;
import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Real servlet, multipart and SSE requests through the original bridge into a hosted default runtime.
 */
class HostedCustomRestHttpTest {
    private static ConfigurableApplicationContext application;
    private static String base;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeAll
    static void start() {
        application = new SpringApplicationBuilder(Application.class).run("--server.port=0",
                "--spring.application.name=hosted-custom-http", "--logging.level.root=ERROR",
                "--openjiuwen.service.custom-rest.query-path=/custom/{conversation}",
                "--spring.servlet.multipart.file-size-threshold=0");
        base = "http://127.0.0.1:" + application.getEnvironment().getProperty("local.server.port");
    }

    @AfterAll
    static void stop() {
        if (application != null) {
            application.close();
        }
    }

    @Test
    void jsonAndSseKeepBodyHeaderAndQueryRoutingNamesAsBusinessFields() throws Exception {
        for (boolean streaming : List.of(false, true)) {
            String conversation = UUID.randomUUID().toString();
            String body = MAPPER.writeValueAsString(Map.of("agent_id", "other", "message", "hello",
                    "stream", streaming));
            var response = send(conversation, body, "application/json");
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).contains(streaming ? "event:custom" : "default-answer");
            assertThat(response.body()).doesNotContain("custom-error");
            var context = adapter().contexts.stream()
                    .filter(item -> conversation.equals(item.pathVariables().get("conversation"))).toList();
            assertThat(context).hasSize(1);
            assertThat(context.get(0).body()).containsEntry("agent_id", "other");
            assertThat(context.get(0).headers()).containsEntry("agent-id", List.of("other"));
            assertThat(context.get(0).queryParams()).containsEntry("agentId", List.of("other"));
            assertOnlyDefaultCalled(conversation);
        }
    }

    @Test
    void multipartKeepsFilesAndFieldsAndExecutesDefaultForJsonAndSse() throws Exception {
        for (boolean streaming : List.of(false, true)) {
            String conversation = UUID.randomUUID().toString();
            String body = "--hosted-boundary\r\nContent-Disposition: form-data; name=\"agent_id\"\r\n\r\nother\r\n"
                    + "--hosted-boundary\r\nContent-Disposition: form-data; name=\"message\"\r\n\r\nhello\r\n"
                    + "--hosted-boundary\r\nContent-Disposition: form-data; name=\"stream\"\r\n\r\n"
                    + streaming + "\r\n"
                    + "--hosted-boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"note.txt\"\r\n"
                    + "Content-Type: text/plain\r\n\r\nfile-content\r\n--hosted-boundary--\r\n";
            var response = send(conversation, body, "multipart/form-data; boundary=hosted-boundary");
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).contains(streaming ? "event:custom" : "default-answer");
            var contexts = adapter().contexts.stream()
                    .filter(item -> conversation.equals(item.pathVariables().get("conversation"))).toList();
            assertThat(contexts).hasSize(1);
            assertThat(contexts.get(0).body()).containsEntry("agent_id", "other");
            assertThat(contexts.get(0).files()).singleElement().satisfies(file -> {
                assertThat(file.filename()).isEqualTo("note.txt");
                assertThat(file.bytes()).isEqualTo("file-content".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            });
            assertOnlyDefaultCalled(conversation);
        }
    }

    @Test
    void explicitTaskFromOtherInstanceIsNotResolvedOrExecuted() throws Exception {
        String conversation = UUID.randomUUID().toString();
        String taskId = "other-" + conversation;
        var catalog = application.getBean(HostedRuntimeCatalog.class);
        catalog.resolve("other").taskStore().save(Task.builder().id(taskId).contextId(conversation)
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED)).build(), true);
        var response = send(conversation, MAPPER.writeValueAsString(Map.of("taskId", taskId, "message", "hello")),
                "application/json");
        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(catalog.resolve("default").taskStore().get(taskId)).isNull();
        assertThat(assertInstanceOf(Echo.class, catalog.resolve("default").handler()).conversations)
                .doesNotContain(conversation);
        assertThat(assertInstanceOf(Echo.class, catalog.resolve("other").handler()).conversations)
                .doesNotContain(conversation);
        assertThat(catalog.resolve("other").taskStore().get(taskId).status().state())
                .isEqualTo(TaskState.TASK_STATE_INPUT_REQUIRED);
    }

    @Test
    void malformedMultipartFailsBeforeAdapterOrAgent() throws Exception {
        String conversation = UUID.randomUUID().toString();
        var response = send(conversation, "broken multipart", "multipart/form-data");
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(response.body()).contains("invalid_multipart");
        assertThat(adapter().contexts).noneMatch(item ->
                conversation.equals(item.pathVariables().get("conversation")));
        var catalog = application.getBean(HostedRuntimeCatalog.class);
        for (String id : List.of("default", "other")) {
            assertThat(assertInstanceOf(Echo.class, catalog.resolve(id).handler()).conversations)
                .doesNotContain(conversation);
        }
    }

    private static HttpResponse<String> send(String conversation, String body, String contentType) throws Exception {
        return CLIENT.send(HttpRequest.newBuilder(URI.create(base + "/custom/" + conversation + "?agentId=other"))
                .timeout(Duration.ofSeconds(20)).header("Content-Type", contentType).header("Agent-Id", "other")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static RecordingAdapter adapter() {
        return application.getBean(RecordingAdapter.class);
    }

    private static void assertOnlyDefaultCalled(String conversation) {
        var catalog = application.getBean(HostedRuntimeCatalog.class);
        assertThat(assertInstanceOf(Echo.class, catalog.resolve("default").handler()).conversations)
                .containsOnlyOnce(conversation);
        assertThat(assertInstanceOf(Echo.class, catalog.resolve("other").handler()).conversations)
                .doesNotContain(conversation);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(CustomRestAutoConfiguration.CustomRestHandler.class)
    static class Application {
        @Bean
        HostedAgentDefinitions definitions() {
            return HostedAgentDefinitions.builder().add("default", new Echo()).add("other", new Echo()).build();
        }

        @Bean
        RecordingAdapter adapter() {
            return new RecordingAdapter();
        }
    }

    static final class Echo implements AgentHandler {
        private final List<String> conversations = new CopyOnWriteArrayList<>();

        @Override
        public QueryResponse query(ServeRequest request) {
            conversations.add(request.getConversationId());
            return new QueryResponse(Map.of("content", "default-answer"), request.getConversationId());
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, query(request).getResult()));
            observer.onComplete();
        }
    }

    static final class RecordingAdapter implements CustomRestProtocolAdapter {
        private final List<Context> contexts = new CopyOnWriteArrayList<>();

        @Override
        public A2ASendCommand toA2ARequest(Context context) {
            contexts.add(context);
            var message = Message.builder().role(Message.Role.ROLE_USER)
                    .contextId(context.pathVariables().get("conversation"))
                    .parts(new TextPart(String.valueOf(context.body().get("message"))));
            if (context.body().get("taskId") instanceof String taskId) {
                message.taskId(taskId);
            }
            return new A2ASendCommand(MessageSendParams.builder().message(message.build()).build(),
                    Boolean.parseBoolean(String.valueOf(context.body().get("stream"))));
        }

        @Override
        public Object fromA2ATask(Task task, Context context) {
            return Map.of("taskId", task.id(), "answer", task.toString());
        }

        @Override
        public SseEvent fromA2AStreamEvent(StreamingEventKind event, Context context) {
            return new SseEvent("custom", Map.of("event", event.toString()));
        }

        @Override
        public Object fromError(CustomRestError error, Context context) {
            return Map.of("custom-error", error.code());
        }

        @Override
        public SseEvent fromStreamError(CustomRestError error, Context context) {
            return new SseEvent("custom-error", error.code());
        }
    }
}
