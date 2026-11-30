/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.HttpContextBridge;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.egress.EgressContextStash;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.identity.TraceContextCarrier;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.runtree.RunTreeRegistrar;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.runtree.RunTreeTaskStoreDecorator;
import com.openjiuwen.service.app.hosting.HostedRuntimeCatalog;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.context.annotation.Bean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Verifies real servlet filter registration, controller selection and response cleanup without a model. */
class HostedObservationHttpTest {
    private static final String CONVERSATION = "same-observed-conversation";
    private static final String TRACE = "11111111111111111111111111111111";
    private static final String OTHER_TRACE = "33333333333333333333333333333333";
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    @Timeout(90)
    void httpFiltersIsolateInstancesAndCleanUpSyncAndStreamingRequests() throws Exception {
        var logging = LoggingSystem.get(getClass().getClassLoader());
        var originalRootLevel = logging.getLoggerConfiguration(LoggingSystem.ROOT_LOGGER_NAME).getConfiguredLevel();
        try (var context = new SpringApplicationBuilder(Application.class).web(WebApplicationType.SERVLET)
                .registerShutdownHook(false).properties("server.port=0", "spring.main.banner-mode=off",
                        "spring.application.name=hosted-observation", "server.servlet.context-path=/gateway",
                        "openjiuwen.service.query.webflux.enabled=true",
                        "openjiuwen.service.otel.enabled=true", "openjiuwen.service.otel.sample-rate=0.0",
                        "openjiuwen.service.otel.endpoint=http://127.0.0.1:9",
                        "openjiuwen.service.trajectory.link.enabled=true", "logging.level.root=WARN").run()) {
            assertThat(context.getBeansOfType(RunTreeRegistrar.class)).isEmpty();
            var catalog = context.getBean(HostedRuntimeCatalog.class);
            for (var target : catalog.instances()) {
                assertThat(target.taskStore()).isInstanceOf(RunTreeTaskStoreDecorator.class);
            }
            String base = "http://127.0.0.1:" + context.getEnvironment().getRequiredProperty("local.server.port")
                    + "/gateway";
            for (String path : List.of("/v1/query", "/v1/query/reactive", "/a2a")) {
                for (String id : List.of("a", "b")) {
                    verifyRequest(base, path, id, false, catalog);
                    verifyRequest(base, path, id, true, catalog);
                }
            }
        } finally {
            logging.setLogLevel(LoggingSystem.ROOT_LOGGER_NAME, originalRootLevel);
        }
    }

    private static void verifyRequest(String base, String path, String id, boolean isStreaming,
            HostedRuntimeCatalog catalog) throws Exception {
        var selected = catalog.resolve(id);
        var other = catalog.resolve("a".equals(id) ? "b" : "a");
        var otherBridge = other.extension(HttpContextBridge.class).orElseThrow();
        var otherStash = other.extension(EgressContextStash.Local.class).orElseThrow();
        var marker = new HttpContextBridge.Entry(Span.getInvalid());
        otherBridge.put(CONVERSATION, marker);
        otherStash.put(CONVERSATION, Context.root());
        other.extension(TraceContextCarrier.class).orElseThrow().put(CONVERSATION,
                new TraceContextCarrier.Entry(OTHER_TRACE, false, "rest", null, Instant.now()));
        String endpoint = "/a2a".equals(path) && "b".equals(id) ? path + "/agents/b" : path;
        var request = HttpRequest.newBuilder(URI.create(base + endpoint)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("traceparent", "00-" + TRACE + "-2222222222222222-00")
                .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(payload(path, id, isStreaming))))
                .build();
        try {
            var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as(endpoint).isEqualTo(200);
            assertThat(response.body()).contains(id + "|" + TRACE + "|" + TRACE);
            var selectedBridge = selected.extension(HttpContextBridge.class).orElseThrow();
            var selectedStash = selected.extension(EgressContextStash.Local.class).orElseThrow();
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while ((selectedBridge.get(CONVERSATION) != null || selectedStash.find(CONVERSATION).isPresent())
                    && System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            assertThat(selectedBridge.get(CONVERSATION)).as("bridge cleanup %s id=%s streaming=%s",
                    endpoint, id, isStreaming).isNull();
            assertThat(selectedStash.find(CONVERSATION)).as("stash cleanup %s id=%s streaming=%s",
                    endpoint, id, isStreaming).isEmpty();
            assertThat(otherBridge.get(CONVERSATION)).isSameAs(marker);
            assertThat(otherStash.find(CONVERSATION)).isPresent();
            assertThat(other.extension(TraceContextCarrier.class).orElseThrow().find(CONVERSATION).orElseThrow()
                    .getTraceId()).isEqualTo(OTHER_TRACE);
        } finally {
            otherBridge.remove(CONVERSATION);
            otherStash.remove(CONVERSATION);
        }
    }

    private static Map<String, Object> payload(String path, String id, boolean isStreaming) {
        if ("/a2a".equals(path)) {
            return Map.of("jsonrpc", "2.0", "id", UUID.randomUUID().toString(),
                    "method", isStreaming ? "SendStreamingMessage" : "SendMessage",
                    "params", Map.of("message", Map.of("role", "ROLE_USER", "contextId", CONVERSATION,
                            "messageId", UUID.randomUUID().toString(), "parts", List.of(Map.of("text", "hello")))));
        }
        Map<String, Object> body = new LinkedHashMap<>(Map.of("conversation_id", CONVERSATION,
                "message", "hello", "stream", isStreaming));
        if ("b".equals(id)) {
            body.put("agent_id", id);
        }
        return body;
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class Application {
        @Bean
        RuntimeRedisClient redisClient() {
            return mock(RuntimeRedisClient.class);
        }

        @Bean
        HostedAgentDefinitions definitions(ObjectProvider<HostedRuntimeCatalog> catalog) {
            return HostedAgentDefinitions.builder().add("a", new ObservedHandler("a", catalog))
                    .add("b", new ObservedHandler("b", catalog)).build();
        }
    }

    private record ObservedHandler(String id, ObjectProvider<HostedRuntimeCatalog> catalog) implements AgentHandler {
        private Map<String, Object> output(ServeRequest request) {
            var target = catalog.getObject().resolve(id);
            String conversation = request.getConversationId();
            var span = target.extension(HttpContextBridge.class).orElseThrow().get(conversation).getSpan();
            var carrier = target.extension(TraceContextCarrier.class).orElseThrow().find(conversation).orElseThrow();
            target.extension(EgressContextStash.Local.class).orElseThrow().put(conversation, Context.root());
            return Map.of("role", "assistant", "content", id + "|" + span.getSpanContext().getTraceId()
                    + "|" + carrier.getTraceId());
        }

        @Override
        public QueryResponse query(ServeRequest request) {
            return new QueryResponse(output(request), request.getConversationId());
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, output(request)));
            observer.onComplete();
        }
    }
}
