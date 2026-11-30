/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.agentfw;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.service.adapters.agentcore.ext.context.RemoteResponseMetadataAccessor;
import com.openjiuwen.service.adapters.agentcore.ext.context.ResponseMetadataAccessor;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;

/**
 * Tests request-scoped response metadata export and remote response lookup.
 *
 * @since 0.1.1
 */
class JiuwenCoreResponseMetadataTest {
    @Test
    void removingOneBusinessEntryPreservesOtherCollectedMetadata() {
        var session = mock(AgentSessionApi.class);
        var values = new LinkedHashMap<String, Object>(Map.of("leadOut", "old", "other", "retained"));
        org.mockito.Mockito.when(session.getEnvs()).thenReturn(
                Map.of(ResponseMetadataAccessor.RESPONSE_METADATA, values));
        ResponseMetadataAccessor.remove(session, "leadOut");
        assertThat(ResponseMetadataAccessor.snapshot(session)).containsExactly(Map.entry("other", "retained"));
        ResponseMetadataAccessor.remove(new Object(), "leadOut");
    }

    @Test
    void queryUsingStreamOnlyAgentExportsOnlySuccessfulMetadata() throws Exception {
        StreamOnlyAgent agent = new StreamOnlyAgent();
        JiuwenCoreAgentExtHandler handler = handler(agent, true);
        assertThat(handler.query(request()).getMetadata()).isEqualTo(Map.of("leadOut", "next-service"));
        agent.failed = true;
        assertThatThrownBy(() -> handler.query(request())).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void invokeErrorEnvelopeDoesNotBecomeSuccessfulResponse() throws Exception {
        MetadataAgent agent = new MetadataAgent();
        agent.nextMetadata = Map.of("leadOut", "unfinished");
        agent.mode = "error-return";
        JiuwenCoreAgentExtHandler handler = handler(agent, true);
        assertThatThrownBy(() -> handler.query(request())).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void synchronousMetadataIsolatedPerInvocation() throws Exception {
        MetadataAgent agent = new MetadataAgent();
        JiuwenCoreAgentExtHandler handler = handler(agent, true);
        agent.nextMetadata = Map.of("leadOut", List.of("next-service"));
        QueryResponse first = handler.query(request());
        AgentSessionApi firstSession = agent.session;
        agent.nextMetadata = Map.of();
        QueryResponse second = handler.query(request());

        assertThat(first.getMetadata()).isEqualTo(Map.of("leadOut", List.of("next-service")));
        assertThat(second.getMetadata()).isEmpty();
        ResponseMetadataAccessor.put(firstSession, "late", true);
        assertThat(first.getMetadata()).doesNotContainKey("late");
        assertThat(ResponseMetadataAccessor.snapshot(agent.session)).isEmpty();
        assertThat(agent.session).isNotSameAs(firstSession);
    }

    @Test
    void streamingMetadataExportsOnlyOnCompletion() throws Exception {
        MetadataAgent agent = new MetadataAgent();
        agent.nextMetadata = Map.of("leadOut", "next-service");
        JiuwenCoreAgentExtHandler handler = handler(agent, true);
        QueryStreamObserver observer = mock(QueryStreamObserver.class);

        handler.streamQuery(request(), observer);

        ArgumentCaptor<QueryResponse> response = ArgumentCaptor.forClass(QueryResponse.class);
        verify(observer).onComplete(response.capture());
        assertThat(response.getValue().getMetadata()).isEqualTo(agent.nextMetadata);
        verify(observer, never()).onError(any());
    }

    @Test
    void disabledFeatureKeepsOldCallbackAndDoesNotExportMetadata() throws Exception {
        MetadataAgent agent = new MetadataAgent();
        agent.nextMetadata = Map.of("leadOut", "not-exported");
        JiuwenCoreAgentExtHandler handler = handler(agent, false);
        QueryStreamObserver observer = mock(QueryStreamObserver.class);

        assertThat(handler.query(request()).getMetadata()).isEmpty();
        handler.streamQuery(request(), observer);

        verify(observer).onComplete();
        verify(observer, never()).onComplete(any(QueryResponse.class));
    }

    @Test
    void interruptedOrCancelledExecutionDoesNotPublishMetadata() throws Exception {
        for (String mode : List.of("interrupt", "cancel", "fail")) {
            MetadataAgent agent = new MetadataAgent();
            agent.nextMetadata = Map.of("leadOut", "unfinished");
            agent.mode = mode;
            JiuwenCoreAgentExtHandler handler = handler(agent, true);
            QueryStreamObserver observer = mock(QueryStreamObserver.class);

            handler.streamQuery(request(), observer);

            verify(observer, never()).onComplete(any(QueryResponse.class));
            if ("interrupt".equals(mode)) {
                assertThat(handler.query(request()).getMetadata()).isNullOrEmpty();
            }
        }
    }

    @Test
    void remoteMetadataUsesCallIdNotRequestMetadata() throws Exception {
        MetadataAgent agent = new MetadataAgent();
        JiuwenCoreAgentExtHandler handler = handler(agent, true);
        setFlag(handler, "requestContextEnabled", true);
        ServeRequest request = request();
        request.setMetadata(Map.of("userAgent", "mobile"));
        request.setRemoteResponseMetadata(Map.of("call-1", Map.of("leadOut", List.of("next-service"))));

        handler.query(request);

        Map<String, Object> detached = RemoteResponseMetadataAccessor.forToolCall(agent.session, "call-1");
        assertThat(detached).containsEntry("leadOut", List.of("next-service"));
        detached.clear();
        assertThat(RemoteResponseMetadataAccessor.forToolCall(agent.session, "call-1")).isNotEmpty();
        assertThat(RemoteResponseMetadataAccessor.forToolCall(agent.session, "missing")).isEmpty();
        assertThat(String.valueOf(agent.session.getEnvs().get("runtime.request_context")))
                .contains("userAgent").doesNotContain("leadOut", "remoteResponseMetadata");
        handler.query(request());
        assertThat(RemoteResponseMetadataAccessor.forToolCall(agent.session, "call-1")).isEmpty();
    }

    @Test
    void accessorCopiesNestedValuesAndCanClearCurrentMetadata() throws Exception {
        MetadataAgent agent = new MetadataAgent();
        handler(agent, true).query(request());
        Map<String, Object> nested = new LinkedHashMap<>(Map.of("next", "service"));
        ResponseMetadataAccessor.put(agent.session, "leadOut", nested);
        nested.put("next", "changed");
        assertThat(ResponseMetadataAccessor.snapshot(agent.session))
                .containsEntry("leadOut", Map.of("next", "service"));
        Map<String, Object> snapshot = ResponseMetadataAccessor.snapshot(agent.session);
        ((Map<?, ?>) snapshot.get("leadOut")).clear();
        assertThat(ResponseMetadataAccessor.snapshot(agent.session))
                .containsEntry("leadOut", Map.of("next", "service"));
        ResponseMetadataAccessor.clear(agent.session);
        assertThat(ResponseMetadataAccessor.snapshot(agent.session)).isEmpty();
    }

    private static JiuwenCoreAgentExtHandler handler(Object agent, boolean enabled) throws Exception {
        JiuwenCoreAgentExtHandler handler = new JiuwenCoreAgentExtHandler(agent);
        setFlag(handler, "responseMetadataEnabled", enabled);
        return handler;
    }

    private static void setFlag(JiuwenCoreAgentExtHandler handler, String name, boolean enabled) throws Exception {
        Field field = JiuwenCoreAgentExtHandler.class.getDeclaredField(name);
        field.setAccessible(true);
        field.setBoolean(handler, enabled);
    }

    private static ServeRequest request() {
        ServeRequest request = new ServeRequest();
        request.setConversationId("response-metadata-test");
        request.setMessages(List.of(Map.of("role", "user", "content", "query")));
        return request;
    }

    /** Base fixture using the native Core agent contract. */
    public abstract static class TestAgent extends BaseAgent {
        protected TestAgent() {
            super(AgentCard.builder().id("metadata-fixture-" + UUID.randomUUID()).build());
        }

        @Override
        public BaseAgent configure(Object config) {
            return this;
        }
    }

    /** Agent fixture that writes metadata while streaming. */
    public static class StreamOnlyAgent extends TestAgent {
        private boolean failed;

        /**
         * Streams either a successful result or an error-shaped result.
         *
         * @param inputs ignored test inputs
         * @param session request session receiving response metadata
         * @param modes requested stream modes
         * @return iterator containing one test result
         */
        public Iterator<Object> stream(Object inputs, AgentSessionApi session, List<StreamMode> modes) {
            ResponseMetadataAccessor.put(session, "leadOut", "next-service");
            return List.<Object>of(failed ? Map.of("type", "error", "output", "failed") : "done").iterator();
        }
    }

    /** Agent fixture that writes metadata for invoke and stream execution. */
    public static class MetadataAgent extends TestAgent {
        private Map<String, Object> nextMetadata = Map.of();
        private String mode = "success";
        private AgentSessionApi session;

        /**
         * Invokes the fixture and returns a result envelope for the selected mode.
         *
         * @param inputs ignored test inputs
         * @param currentSession request session receiving response metadata
         * @return result envelope for the selected test mode
         */
        public Object invoke(Object inputs, AgentSessionApi currentSession) {
            collect(currentSession);
            if ("error-return".equals(mode)) {
                return Map.of("result_type", "error", "output", "failed");
            }
            return "interrupt".equals(mode)
                    ? Map.of("result_type", "interrupt", "state", List.of(interrupt()))
                    : Map.of("content", "done");
        }

        /**
         * Streams the fixture result for the selected mode.
         *
         * @param inputs ignored test inputs
         * @param currentSession request session receiving response metadata
         * @param modes requested stream modes
         * @return iterator containing one test result
         */
        public Iterator<Object> stream(Object inputs, AgentSessionApi currentSession, List<StreamMode> modes) {
            collect(currentSession);
            if ("cancel".equals(mode)) {
                throw new CancellationException("cancelled");
            }
            if ("fail".equals(mode)) {
                throw new IllegalStateException("failed");
            }
            return List.<Object>of("interrupt".equals(mode) ? interrupt() : "done").iterator();
        }

        private void collect(AgentSessionApi currentSession) {
            session = currentSession;
            ResponseMetadataAccessor.putAll(currentSession, nextMetadata);
        }

        private Map<String, Object> interrupt() {
            return Map.of("type", "__interaction__", "message", "confirm", "index", 0,
                    "context", Map.of("_interrupt_kind", "ask_user"));
        }
    }
}

