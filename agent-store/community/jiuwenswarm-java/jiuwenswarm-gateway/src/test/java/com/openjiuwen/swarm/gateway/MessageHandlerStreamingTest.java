package com.openjiuwen.swarm.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.common.schema.EventType;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.ReqMethod;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;
import com.openjiuwen.swarm.gateway.routing.AgentServerClient;
import com.openjiuwen.swarm.gateway.message_handler.MessageHandler;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;

class MessageHandlerStreamingTest {
    @org.junit.jupiter.api.BeforeEach
    @org.junit.jupiter.api.AfterEach
    void clearLegacySingleton() throws Exception {
        java.lang.reflect.Field field = MessageHandler.class.getDeclaredField("instance");
        field.setAccessible(true);
        field.set(null, null);
    }

    @Test
    void cancellationAfterServerFinalDoesNotPublishAnotherFinal() throws Exception {
        CountDownLatch closed = new CountDownLatch(1);
        AgentServerClient client = new ControlledStreamingClient(new CountDownLatch(0), closed, true);
        MessageHandler handler = new MessageHandler(client);
        handler.startForwarding().join();
        try {
            Message request = new Message("cancel-request", "req", "web", "cancel-session",
                    new LinkedHashMap<>(Map.of("query", "hello")), 1.0, true);
            request.setReqMethod(ReqMethod.CHAT_SEND);
            request.setStream(true);
            handler.handleMessage(request);
            assertThat(handler.consumeRobotMessages(2, TimeUnit.SECONDS).getEventType())
                    .isEqualTo(EventType.CHAT_PROCESSING_STATUS);
            assertThat(handler.consumeRobotMessages(2, TimeUnit.SECONDS).getPayload())
                    .containsEntry("event_type", "chat.final").containsEntry("cancelled", true);
            assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(handler.consumeRobotMessages(300, TimeUnit.MILLISECONDS)).isNull();
        } finally {
            handler.stopForwarding().join();
        }
    }

    @Test
    void historyStreamDoesNotStartOrStopAnAgentExecution() throws Exception {
        CountDownLatch closed = new CountDownLatch(1);
        MessageHandler handler = new MessageHandler(new ControlledStreamingClient(new CountDownLatch(0), closed));
        handler.startForwarding().join();
        try {
            Message request = new Message("history-1", "req", "web", "session-1",
                    new LinkedHashMap<>(Map.of("session_id", "session-1")), 1.0, true);
            request.setReqMethod(ReqMethod.HISTORY_GET);
            request.setStream(true);
            handler.handleMessage(request);
            assertThat(handler.consumeRobotMessages(2, TimeUnit.SECONDS).getPayload()).containsEntry("content", "first");
            assertThat(handler.consumeRobotMessages(2, TimeUnit.SECONDS).getPayload()).containsEntry("content", "second");
            assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(handler.consumeRobotMessages(300, TimeUnit.MILLISECONDS)).isNull();
        } finally {
            handler.stopForwarding().join();
        }
    }

    @Test
    void publishesFirstChunkBeforeTheSecondChunkExistsAndClosesSource() throws Exception {
        CountDownLatch allowSecond = new CountDownLatch(1);
        CountDownLatch sourceClosed = new CountDownLatch(1);
        AgentServerClient client = new ControlledStreamingClient(allowSecond, sourceClosed);
        MessageHandler handler = new MessageHandler(client);
        handler.startForwarding().join();
        try {
            Message request = new Message("request-1", "req", "web", "session-1",
                    new LinkedHashMap<>(Map.of("query", "hello")), 1.0, true);
            request.setReqMethod(ReqMethod.CHAT_SEND);
            request.setStream(true);
            request.setUserId("alice");
            handler.handleMessage(request);

            Message processing = handler.consumeRobotMessages(2, TimeUnit.SECONDS);
            Message firstChunk = handler.consumeRobotMessages(2, TimeUnit.SECONDS);
            assertThat(processing.getEventType()).isEqualTo(EventType.CHAT_PROCESSING_STATUS);
            assertThat(firstChunk.getPayload()).containsEntry("content", "first");
            assertThat(allowSecond.getCount()).isOne();

            allowSecond.countDown();
            Message secondChunk = handler.consumeRobotMessages(2, TimeUnit.SECONDS);
            assertThat(secondChunk.getPayload()).containsEntry("content", "second");
            assertThat(sourceClosed.await(2, TimeUnit.SECONDS)).isTrue();
        } finally {
            allowSecond.countDown();
            handler.stopForwarding().join();
        }
    }

    private static final class ControlledStreamingClient implements AgentServerClient {
        private final CountDownLatch allowSecond;
        private final CountDownLatch sourceClosed;
        private final boolean cancelAfterFinal;

        private ControlledStreamingClient(CountDownLatch allowSecond, CountDownLatch sourceClosed) {
            this(allowSecond, sourceClosed, false);
        }

        private ControlledStreamingClient(CountDownLatch allowSecond, CountDownLatch sourceClosed, boolean cancelAfterFinal) {
            this.allowSecond = allowSecond;
            this.sourceClosed = sourceClosed;
            this.cancelAfterFinal = cancelAfterFinal;
        }

        @Override public CompletableFuture<Void> connect(String uri) { return CompletableFuture.completedFuture(null); }
        @Override public CompletableFuture<Void> disconnect() { return CompletableFuture.completedFuture(null); }
        @Override public void setOrUpdateServerConfig(Map<String, Object> config, Map<String, String> env) { }
        @Override public CompletableFuture<AgentResponse> sendRequest(E2AEnvelope envelope) {
            return CompletableFuture.failedFuture(new AssertionError("unary path was not expected"));
        }
        @Override public void setServerPushHandler(Function<Map<String, Object>, CompletableFuture<Void>> handler) { }

        @Override
        public Stream<AgentResponseChunk> sendRequestStream(E2AEnvelope envelope) {
            Spliterator<AgentResponseChunk> source = new Spliterators.AbstractSpliterator<>(2, Spliterator.ORDERED) {
                private int index;

                @Override
                public boolean tryAdvance(Consumer<? super AgentResponseChunk> action) {
                    if (cancelAfterFinal && index > 0) throw new java.util.concurrent.CancellationException();
                    if (index >= 2) return false;
                    if (index == 1) {
                        try {
                            allowSecond.await();
                        } catch (InterruptedException error) {
                            Thread.currentThread().interrupt();
                            return false;
                        }
                    }
                    AgentResponseChunk chunk = new AgentResponseChunk(envelope.getRequestId(), envelope.getChannel());
                    chunk.setPayload(Map.of("content", index++ == 0 ? "first" : "second"));
                    if (cancelAfterFinal) chunk.setPayload(Map.of("event_type", "chat.final", "cancelled", true));
                    action.accept(chunk);
                    return true;
                }
            };
            return StreamSupport.stream(source, false).onClose(sourceClosed::countDown);
        }
    }
}
