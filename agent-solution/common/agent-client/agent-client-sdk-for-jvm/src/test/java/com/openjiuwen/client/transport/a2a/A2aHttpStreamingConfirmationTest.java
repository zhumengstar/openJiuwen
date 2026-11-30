/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.transport.a2a;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.client.api.AgentClient;
import com.openjiuwen.client.api.AgentClients;
import com.openjiuwen.client.api.EndpointType;
import com.openjiuwen.client.api.InvocationCall;
import com.openjiuwen.client.api.InvocationEvent;
import com.openjiuwen.client.api.InvocationMode;
import com.openjiuwen.client.api.InvocationRequest;
import com.openjiuwen.client.api.InvocationSnapshot;
import com.openjiuwen.client.api.TaskState;
import com.openjiuwen.client.api.ToolConfirmation;
import com.openjiuwen.client.api.ToolConfirmationResponse;
import com.openjiuwen.client.tool.spi.LocalToolDescriptor;
import com.openjiuwen.client.tool.spi.ToolExecutionRecord;
import com.openjiuwen.client.tool.spi.ToolExposurePolicy;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpExchange;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/**
 * 基于桩服务的护栏确认全流程：确认 → 允许 / 取消 / 超时 → 终态，以及断线恢复与非流式调用。
 *
 * @since 2026-09-17
 */
class A2aHttpStreamingConfirmationTest {
    private static final String TASK = "task-guard";
    private static final long WAIT_SECONDS = 5L;

    @Test
    void allowResumesTheSameInvocationUntilCompleted() throws Exception {
        try (Stub stub = new Stub("ctx-allow", "TASK_STATE_COMPLETED")) {
            try (AgentClient client = stub.client(null)) {
                stub.registerEcho(client);
                Observed observed = stub.invoke(client, InvocationMode.STREAMING);
                ToolConfirmation confirmation = observed.awaitConfirmation();
                assertEquals("call_1", confirmation.toolCallId());
                assertEquals(ToolConfirmation.RiskLevel.HIGH, confirmation.riskLevel());

                client.respondToConfirmation(ToolConfirmationResponse.resume(observed.call.invocationRef(),
                        "call_1")).toCompletableFuture().get(WAIT_SECONDS, TimeUnit.SECONDS);

                InvocationSnapshot done = observed.call.completion().toCompletableFuture()
                        .get(WAIT_SECONDS, TimeUnit.SECONDS);
                assertEquals(TaskState.COMPLETED, done.state());
                assertEquals("hello-guardrail", done.outputText());
                JsonNode resume = stub.resumes.poll(WAIT_SECONDS, TimeUnit.SECONDS);
                JsonNode message = resume.path("params").path("message");
                assertEquals(TASK, message.path("taskId").asText());
                assertEquals("ctx-allow", message.path("contextId").asText());
                assertEquals("allow", message.path("parts").get(1).path("data").path("guardrail_confirm")
                        .path("action").asText());
                // completion() 先结算；等待订阅者收完事件后再断言状态顺序。
                observed.eventsCompleted.get(WAIT_SECONDS, TimeUnit.SECONDS);
                assertEquals(List.of(TaskState.INPUT_REQUIRED, TaskState.WORKING),
                        observed.statesAfterConfirmation());
                assertEquals(0, stub.localToolRuns.get(), "a confirmation is never run as a client tool");
            }
        }
    }

    @Test
    void cancelSettlesTheInvocationAsCanceled() throws Exception {
        try (Stub stub = new Stub("ctx-cancel", "TASK_STATE_CANCELED")) {
            try (AgentClient client = stub.client(null)) {
                Observed observed = stub.invoke(client, InvocationMode.STREAMING);
                observed.awaitConfirmation();
                client.respondToConfirmation(ToolConfirmationResponse.cancel(observed.call.invocationRef(),
                        "call_1", "不需要了"));

                InvocationSnapshot done = observed.call.completion().toCompletableFuture()
                        .get(WAIT_SECONDS, TimeUnit.SECONDS);
                assertEquals(TaskState.CANCELED, done.state());
                JsonNode confirm = stub.resumes.poll(WAIT_SECONDS, TimeUnit.SECONDS)
                        .path("params").path("message").path("parts").get(1).path("data").path("guardrail_confirm");
                assertEquals("cancel", confirm.path("action").asText());
                assertEquals("不需要了", confirm.path("feedback").asText());
            }
        }
    }

    @Test
    void timeoutRejectsAutomatically() throws Exception {
        try (Stub stub = new Stub("ctx-timeout", "TASK_STATE_COMPLETED")) {
            try (AgentClient client = stub.client(Duration.ofMillis(200))) {
                Observed observed = stub.invoke(client, InvocationMode.STREAMING);
                ToolConfirmation confirmation = observed.awaitConfirmation();
                assertTrue(confirmation.deadline().isPresent());

                InvocationSnapshot done = observed.call.completion().toCompletableFuture()
                        .get(WAIT_SECONDS, TimeUnit.SECONDS);
                assertEquals(TaskState.COMPLETED, done.state());
                observed.awaitEvent(InvocationEvent.ToolConfirmationTimedOut.class, e -> true);
                assertTrue(observed.indexOf(InvocationEvent.ToolConfirmationTimedOut.class)
                                < observed.indexOf(InvocationEvent.Completed.class),
                        "the timeout notice must reach the business before the call completes");
                JsonNode confirm = stub.resumes.poll(WAIT_SECONDS, TimeUnit.SECONDS)
                        .path("params").path("message").path("parts").get(1).path("data").path("guardrail_confirm");
                assertEquals("reject", confirm.path("action").asText());
                assertEquals(1, stub.resumeCount.get());
            }
        }
    }

    @Test
    void confirmationIsRecoveredAfterTheStreamDrops() throws Exception {
        try (Stub stub = new Stub("ctx-recover", "TASK_STATE_COMPLETED")) {
            stub.dropBeforeInterrupt = true;
            try (AgentClient client = stub.client(null)) {
                Observed observed = stub.invoke(client, InvocationMode.STREAMING);
                ToolConfirmation confirmation = observed.awaitConfirmation();
                assertEquals("call_1", confirmation.toolCallId());

                InvocationSnapshot queried = client.getInvocation(observed.call.invocationRef())
                        .toCompletableFuture().get(WAIT_SECONDS, TimeUnit.SECONDS);
                assertEquals(List.of("call_1"), queried.pendingConfirmations().stream()
                        .map(ToolConfirmation::toolCallId).toList());
                TimeUnit.MILLISECONDS.sleep(100);
                assertEquals(1, observed.events.stream()
                        .filter(InvocationEvent.ToolConfirmationRequired.class::isInstance).count(),
                        "recovered confirmation is delivered once");

                client.respondToConfirmation(ToolConfirmationResponse.resume(observed.call.invocationRef(),
                        "call_1"));
                assertEquals(TaskState.COMPLETED, observed.call.completion().toCompletableFuture()
                        .get(WAIT_SECONDS, TimeUnit.SECONDS).state());
            }
        }
    }

    @Test
    void blockingInvocationKeepsWaitingForTheConfirmation() throws Exception {
        try (Stub stub = new Stub("ctx-blocking", "TASK_STATE_COMPLETED")) {
            try (AgentClient client = stub.client(null)) {
                Observed observed = stub.invoke(client, InvocationMode.BLOCKING);
                observed.awaitConfirmation();
                TimeUnit.MILLISECONDS.sleep(100);
                assertFalse(observed.call.completion().toCompletableFuture().isDone(),
                        "a pending confirmation must keep the call open");

                client.respondToConfirmation(ToolConfirmationResponse.reject(observed.call.invocationRef(),
                        "call_1", "换个办法"));
                InvocationSnapshot done = observed.call.completion().toCompletableFuture()
                        .get(WAIT_SECONDS, TimeUnit.SECONDS);
                assertEquals(TaskState.COMPLETED, done.state());
                JsonNode resume = stub.resumes.poll(WAIT_SECONDS, TimeUnit.SECONDS);
                assertEquals("SendMessage", resume.path("method").asText());
                assertEquals("reject", resume.path("params").path("message").path("parts").get(1)
                        .path("data").path("guardrail_confirm").path("action").asText());
            }
        }
    }

    @Test
    void rejectedResumeKeepsTheCallAndReopensTheConfirmation() throws Exception {
        try (Stub stub = new Stub("ctx-rejected", "TASK_STATE_COMPLETED")) {
            stub.firstResume = "reject";
            try (AgentClient client = stub.client(null)) {
                Observed observed = stub.invoke(client, InvocationMode.STREAMING);
                observed.awaitConfirmation();
                CompletableFuture<Void> first = client.respondToConfirmation(ToolConfirmationResponse.resume(
                        observed.call.invocationRef(), "call_1")).toCompletableFuture();
                assertThrows(ExecutionException.class, () -> first.get(WAIT_SECONDS, TimeUnit.SECONDS));

                observed.awaitConfirmations(2);
                assertFalse(observed.call.completion().toCompletableFuture().isDone());
                client.respondToConfirmation(ToolConfirmationResponse.resume(observed.call.invocationRef(),
                        "call_1"));
                assertEquals(TaskState.COMPLETED, observed.call.completion().toCompletableFuture()
                        .get(WAIT_SECONDS, TimeUnit.SECONDS).state());
                assertEquals(2, stub.resumeCount.get());
            }
        }
    }

    @Test
    void confirmationAskedAgainForTheSameCallIsDeliveredAgain() throws Exception {
        try (Stub stub = new Stub("ctx-ask-again", "TASK_STATE_COMPLETED")) {
            stub.firstResume = "ask-again";
            try (AgentClient client = stub.client(null)) {
                Observed observed = stub.invoke(client, InvocationMode.STREAMING);
                observed.awaitConfirmation();
                client.respondToConfirmation(ToolConfirmationResponse.resume(observed.call.invocationRef(),
                        "call_1"));

                observed.awaitConfirmations(2);
                client.respondToConfirmation(ToolConfirmationResponse.resume(observed.call.invocationRef(),
                        "call_1"));
                assertEquals(TaskState.COMPLETED, observed.call.completion().toCompletableFuture()
                        .get(WAIT_SECONDS, TimeUnit.SECONDS).state());
            }
        }
    }

    @Test
    void blockingResumeStillAskingReopensTheConfirmation() throws Exception {
        try (Stub stub = new Stub("ctx-blocking-again", "TASK_STATE_COMPLETED")) {
            stub.firstResume = "ask-again-unary";
            try (AgentClient client = stub.client(null)) {
                Observed observed = stub.invoke(client, InvocationMode.BLOCKING);
                observed.awaitConfirmation();
                client.respondToConfirmation(ToolConfirmationResponse.resume(observed.call.invocationRef(),
                        "call_1"));
                observed.awaitConfirmations(2);
                client.respondToConfirmation(ToolConfirmationResponse.resume(observed.call.invocationRef(),
                        "call_1"));
                assertEquals(TaskState.COMPLETED, observed.call.completion().toCompletableFuture()
                        .get(WAIT_SECONDS, TimeUnit.SECONDS).state());
            }
        }
    }

    /**
     * 模拟开启护栏的 runtime。
     */
    private static final class Stub implements AutoCloseable {
        final String contextId;
        final String resumeTerminal;
        final BlockingQueue<JsonNode> resumes = new LinkedBlockingQueue<>();
        final AtomicInteger resumeCount = new AtomicInteger();
        final AtomicInteger localToolRuns = new AtomicInteger();
        final CountDownLatch subscribed = new CountDownLatch(1);
        volatile boolean dropBeforeInterrupt;

        /** 第一次续发的应对：{@code null} 正常处理，{@code "reject"} 回 503，{@code "ask-again"} 重新要求确认。 */
        volatile String firstResume;
        final A2aHttpTestSupport.TestServer server;

        Stub(String contextId, String resumeTerminal) throws IOException {
            this.contextId = contextId;
            this.resumeTerminal = resumeTerminal;
            this.server = A2aHttpTestSupport.start(this::handle);
        }

        AgentClient client(Duration confirmationTimeout) {
            return AgentClients.builder()
                    .endpointType(EndpointType.RUNTIME)
                    .endpointUrl(server.baseUrl())
                    .toolConfirmationTimeout(confirmationTimeout)
                    .build();
        }

        void registerEcho(AgentClient client) {
            client.tools().register(LocalToolDescriptor.builder("bash").displayName("bash")
                    .description("bash").build(), (invocation, context) -> {
                        localToolRuns.incrementAndGet();
                        return ToolExecutionRecord.ok(invocation.toolCallId(), Map.of());
                    });
            client.exposeInConversation(contextId, ToolExposurePolicy.allow("bash"));
        }

        Observed invoke(AgentClient client, InvocationMode mode) {
            InvocationCall call = client.invoke(InvocationRequest.runtimeBuilder()
                    .conversationId(contextId)
                    .mode(mode)
                    .input("执行命令 echo hello-guardrail")
                    .build());
            Observed observed = new Observed(call);
            call.events().subscribe(observed);
            subscribed.countDown();
            return observed;
        }

        private void handle(JsonNode request, HttpExchange exchange) throws IOException {
            String method = request.path("method").asText();
            String taskId = request.path("params").path("message").path("taskId").asText("");
            String interrupt = ConfirmationWire.edpaInterrupt("call_1", "high");
            if ("GetTask".equals(method)) {
                A2aHttpTestSupport.json(exchange, ConfirmationWire.inputRequiredTask(TASK, contextId, interrupt));
            } else if ("SubscribeToTask".equals(method)) {
                sseFrames(exchange, ConfirmationWire.inputRequiredFrame(TASK, contextId, interrupt));
            } else if (taskId.isBlank()) {
                awaitSubscriber();
                if ("SendMessage".equals(method)) {
                    A2aHttpTestSupport.json(exchange, ConfirmationWire.inputRequiredTask(TASK, contextId, interrupt));
                } else if (dropBeforeInterrupt) {
                    sseFrames(exchange, ConfirmationWire.statusFrame(TASK, contextId, "TASK_STATE_WORKING"));
                } else {
                    sseFrames(exchange, ConfirmationWire.statusFrame(TASK, contextId, "TASK_STATE_WORKING"),
                            ConfirmationWire.inputRequiredFrame(TASK, contextId, interrupt));
                }
            } else {
                handleResume(request, exchange, method, interrupt);
            }
        }

        private void handleResume(JsonNode request, HttpExchange exchange, String method, String interrupt)
                throws IOException {
            int attempt = resumeCount.incrementAndGet();
            resumes.add(request);
            if (attempt == 1 && "reject".equals(firstResume)) {
                unavailable(exchange);
                return;
            }
            if (attempt == 1 && "ask-again-unary".equals(firstResume)) {
                A2aHttpTestSupport.json(exchange, ConfirmationWire.inputRequiredTask(TASK, contextId, interrupt));
                return;
            }
            if (attempt == 1 && "ask-again".equals(firstResume)) {
                sseFrames(exchange, ConfirmationWire.statusFrame(TASK, contextId, "TASK_STATE_WORKING"),
                        ConfirmationWire.inputRequiredFrame(TASK, contextId, interrupt));
                return;
            }
            String terminal = "{\"jsonrpc\":\"2.0\",\"result\":{\"id\":\"" + TASK + "\",\"contextId\":\""
                    + contextId + "\",\"status\":{\"state\":\"" + resumeTerminal + "\"},"
                    + "\"artifacts\":[{\"artifactId\":\"out\",\"parts\":[{\"text\":\"hello-guardrail\"}]}]}}";
            if ("SendMessage".equals(method)) {
                A2aHttpTestSupport.json(exchange, terminal);
            } else {
                sseFrames(exchange, ConfirmationWire.statusFrame(TASK, contextId, "TASK_STATE_WORKING"),
                        terminal);
            }
        }

        private static void unavailable(HttpExchange exchange) throws IOException {
            byte[] body = "{\"code\":\"SERVICE_UNAVAILABLE\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(503, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
            exchange.close();
        }

        private void awaitSubscriber() throws IOException {
            try {
                subscribed.await(WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new IOException("interrupted while waiting for the test subscriber", e);
            }
        }

        private static void sseFrames(HttpExchange exchange, String... frames) throws IOException {
            StringBuilder body = new StringBuilder();
            for (String frame : frames) {
                body.append("event: jsonrpc\ndata: ").append(frame).append("\n\n");
            }
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
            exchange.close();
        }

        @Override
        public void close() {
            server.close();
        }
    }

    /**
     * 业务侧事件记录。
     */
    private static final class Observed implements Flow.Subscriber<InvocationEvent> {
        final InvocationCall call;
        final List<InvocationEvent> events = new CopyOnWriteArrayList<>();
        final CompletableFuture<Void> eventsCompleted = new CompletableFuture<>();

        Observed(InvocationCall call) {
            this.call = call;
        }

        void awaitConfirmations(int expected) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
            while (System.nanoTime() < deadline && confirmationCount() < expected) {
                TimeUnit.MILLISECONDS.sleep(10);
            }
            TimeUnit.MILLISECONDS.sleep(50);
            assertEquals(expected, confirmationCount(), () -> "events: " + events);
        }

        long confirmationCount() {
            return events.stream().filter(InvocationEvent.ToolConfirmationRequired.class::isInstance).count();
        }

        <T extends InvocationEvent> void awaitEvent(Class<T> type, Predicate<T> filter)
                throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
            while (System.nanoTime() < deadline) {
                for (InvocationEvent e : events) {
                    if (type.isInstance(e) && filter.test(type.cast(e))) {
                        return;
                    }
                }
                TimeUnit.MILLISECONDS.sleep(10);
            }
            throw new AssertionError("no matching " + type.getSimpleName() + " in " + events);
        }

        ToolConfirmation awaitConfirmation() throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
            while (System.nanoTime() < deadline) {
                for (InvocationEvent e : events) {
                    if (e instanceof InvocationEvent.ToolConfirmationRequired required) {
                        return required.confirmation();
                    }
                }
                TimeUnit.MILLISECONDS.sleep(10);
            }
            throw new AssertionError("no confirmation in " + events);
        }

        int indexOf(Class<? extends InvocationEvent> type) {
            for (int i = 0; i < events.size(); i++) {
                if (type.isInstance(events.get(i))) {
                    return i;
                }
            }
            return Integer.MAX_VALUE;
        }

        List<TaskState> statesAfterConfirmation() {
            List<TaskState> states = new java.util.ArrayList<>();
            boolean seen = false;
            for (InvocationEvent e : events) {
                seen |= e instanceof InvocationEvent.ToolConfirmationRequired;
                if (e instanceof InvocationEvent.StatusChanged s && (seen || s.state() == TaskState.INPUT_REQUIRED)) {
                    states.add(s.state());
                }
            }
            return states;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(InvocationEvent item) {
            events.add(item);
        }

        @Override
        public void onError(Throwable throwable) {
            events.add(new InvocationEvent.ProtocolDiagnostic(call.invocationRef(), "TEST_ERROR",
                    String.valueOf(throwable)));
            eventsCompleted.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            eventsCompleted.complete(null);
        }
    }
}
