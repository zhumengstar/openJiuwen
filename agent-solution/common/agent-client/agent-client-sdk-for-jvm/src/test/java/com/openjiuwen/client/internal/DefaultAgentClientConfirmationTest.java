/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.internal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.client.api.AgentClient;
import com.openjiuwen.client.api.AgentClients;
import com.openjiuwen.client.api.ContinueInputRequest;
import com.openjiuwen.client.api.ErrorCodes;
import com.openjiuwen.client.api.InvocationCall;
import com.openjiuwen.client.api.InvocationEvent;
import com.openjiuwen.client.api.InvocationMode;
import com.openjiuwen.client.api.InvocationNotResumableException;
import com.openjiuwen.client.api.InvocationRequest;
import com.openjiuwen.client.api.InvocationSnapshot;
import com.openjiuwen.client.api.TaskState;
import com.openjiuwen.client.api.ToolConfirmation;
import com.openjiuwen.client.api.ToolConfirmationResponse;
import com.openjiuwen.client.transport.spi.TransportProvider;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Flow;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.SubmissionPublisher;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/**
 * 内核侧确认登记、提交、超时与清理测试（传输层用可控假实现）。
 *
 * @since 2026-09-17
 */
class DefaultAgentClientConfirmationTest {
    private static final long WAIT_SECONDS = 5L;

    private final FakeTransport transport = new FakeTransport();
    private AgentClient client;

    @AfterEach
    void closeClient() {
        if (client != null) {
            client.close();
        }
    }

    @Test
    void deliversEachConfirmationOnceAndSubmitsAllowOnTheSameTask() throws Exception {
        client = build(null);
        Session s = start("inv-1", "task-1");
        s.emit(new InvocationEvent.StatusChanged("inv-1", TaskState.INPUT_REQUIRED, false));
        s.confirm("call_1");
        s.confirm("call_1");
        ToolConfirmation delivered = s.await(InvocationEvent.ToolConfirmationRequired.class).confirmation();
        assertTrue(delivered.deadline().isEmpty());

        CompletionStage<Void> submitted = client.respondToConfirmation(
                ToolConfirmationResponse.resume("inv-1", "call_1").withIdempotencyKey("key-1"));

        TransportProvider.ResumeCommand cmd = transport.nextResume();
        assertEquals("task-1", cmd.taskRef());
        assertEquals("conv-inv-1", cmd.conversationId());
        assertEquals("key-1", cmd.messageId());
        assertEquals("allow", cmd.observationText());
        assertEquals(TransportProvider.ResumeDelivery.EXISTING_STREAM, cmd.delivery());
        assertEquals(Map.of("action", "allow", "tool_call_id", "call_1"), cmd.confirmation());
        assertFalse(submitted.toCompletableFuture().isDone(), "accepted only once the server makes progress");

        s.emit(new InvocationEvent.StatusChanged("inv-1", TaskState.WORKING, false));
        submitted.toCompletableFuture().get(WAIT_SECONDS, TimeUnit.SECONDS);
        s.emit(new InvocationEvent.Completed("inv-1", "done"));
        InvocationSnapshot done = s.call.completion().toCompletableFuture().get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertEquals(TaskState.COMPLETED, done.state());
        assertEquals(1, s.count(InvocationEvent.ToolConfirmationRequired.class));
        assertTrue(transport.resumes.isEmpty(), "exactly one submission was sent");
    }

    @Test
    void rejectCarriesFeedbackAndSecondAnswerIsRefusedLocally() throws Exception {
        client = build(null);
        Session s = start("inv-1", "task-1");
        s.confirm("call_1");
        s.await(InvocationEvent.ToolConfirmationRequired.class);

        client.respondToConfirmation(ToolConfirmationResponse.reject("inv-1", "call_1", "不允许"));
        assertEquals(Map.of("action", "reject", "tool_call_id", "call_1", "feedback", "不允许"),
                transport.nextResume().confirmation());

        InvocationNotResumableException again = assertThrows(InvocationNotResumableException.class,
                () -> client.respondToConfirmation(ToolConfirmationResponse.resume("inv-1", "call_1")));
        assertEquals(ErrorCodes.CONFIRMATION_ALREADY_ANSWERED, again.code());
        assertTrue(transport.resumes.isEmpty());
    }

    @Test
    void localPreconditionsFailWithoutSendingAnything() throws Exception {
        client = build(null);
        Session s = start("inv-1", "task-1");
        s.emit(new InvocationEvent.ToolConfirmationRequired("inv-1",
                Confirmations.withActions("call_1", List.of(ToolConfirmation.ConfirmAction.RESUME,
                        ToolConfirmation.ConfirmAction.REJECT))));
        s.await(InvocationEvent.ToolConfirmationRequired.class);

        IllegalArgumentException notOffered = assertThrows(IllegalArgumentException.class,
                () -> client.respondToConfirmation(ToolConfirmationResponse.cancel("inv-1", "call_1", null)));
        assertTrue(notOffered.getMessage().startsWith(ErrorCodes.CONFIRMATION_ACTION_NOT_OFFERED));

        InvocationNotResumableException unknown = assertThrows(InvocationNotResumableException.class,
                () -> client.respondToConfirmation(ToolConfirmationResponse.resume("inv-1", "call_x")));
        assertEquals(ErrorCodes.CONFIRMATION_NOT_PENDING, unknown.code());

        InvocationNotResumableException text = assertThrows(InvocationNotResumableException.class,
                () -> client.continueInput(ContinueInputRequest.builder().conversationId("conv-inv-1")
                        .relatedInvocationRef("inv-1").input("yes").build()));
        assertEquals(ErrorCodes.RELATED_NOT_RESUMABLE, text.code());
        assertTrue(transport.resumes.isEmpty());

        // 预检失败不占用单飞门，仍可正常回答。
        client.respondToConfirmation(ToolConfirmationResponse.resume("inv-1", "call_1"));
        assertEquals("allow", transport.nextResume().confirmation().get("action"));
    }

    @Test
    void closedInvocationOrClientRefusesAnswers() throws Exception {
        client = build(Duration.ofMillis(100));
        Session a = start("inv-a", "task-a");
        Session b = start("inv-b", "task-b");
        a.confirm("call_1");
        b.confirm("call_1");
        a.await(InvocationEvent.ToolConfirmationRequired.class);
        b.await(InvocationEvent.ToolConfirmationRequired.class);

        a.call.close();
        InvocationNotResumableException closed = assertThrows(InvocationNotResumableException.class,
                () -> client.respondToConfirmation(ToolConfirmationResponse.resume("inv-a", "call_1")));
        assertEquals(ErrorCodes.CONFIRMATION_CONTEXT_CLOSED, closed.code());

        client.close();
        InvocationNotResumableException clientClosed = assertThrows(InvocationNotResumableException.class,
                () -> client.respondToConfirmation(ToolConfirmationResponse.resume("inv-b", "call_1")));
        assertEquals(ErrorCodes.CONFIRMATION_CONTEXT_CLOSED, clientClosed.code());
        TimeUnit.MILLISECONDS.sleep(300);
        assertTrue(transport.resumes.isEmpty(), "timers of closed contexts never fire");
    }

    @Test
    void answeringOneInvocationLeavesOthersUntouched() throws Exception {
        client = build(null);
        Session a = start("inv-a", "task-a");
        Session b = start("inv-b", "task-b");
        a.confirm("call_1");
        b.confirm("call_1");
        b.confirm("call_2");
        a.await(InvocationEvent.ToolConfirmationRequired.class);
        b.awaitCount(InvocationEvent.ToolConfirmationRequired.class, 2);

        client.respondToConfirmation(ToolConfirmationResponse.reject("inv-b", "call_1", null));
        assertEquals("task-b", transport.nextResume().taskRef());

        client.respondToConfirmation(ToolConfirmationResponse.resume("inv-a", "call_1"));
        assertEquals("task-a", transport.nextResume().taskRef());
        client.respondToConfirmation(ToolConfirmationResponse.resume("inv-b", "call_2"));
        TransportProvider.ResumeCommand second = transport.nextResume();
        assertEquals("task-b", second.taskRef());
        assertEquals("call_2", second.confirmation().get("tool_call_id"));
    }

    @Test
    void timeoutRejectsOnceAndTellsTheBusiness() throws Exception {
        Duration timeout = Duration.ofMillis(100);
        client = build(timeout);
        Session s = start("inv-1", "task-1");
        s.confirm("call_1");
        ToolConfirmation delivered = s.await(InvocationEvent.ToolConfirmationRequired.class).confirmation();
        assertEquals(delivered.receivedAt().plus(timeout), delivered.deadline().orElseThrow());

        InvocationEvent.ToolConfirmationTimedOut timedOut = s.await(InvocationEvent.ToolConfirmationTimedOut.class);
        assertEquals("call_1", timedOut.toolCallId());
        assertEquals(timeout, timedOut.timeout());
        TransportProvider.ResumeCommand cmd = transport.nextResume();
        assertEquals("reject", cmd.confirmation().get("action"));
        assertEquals(DefaultAgentClient.CONFIRMATION_TIMEOUT_FEEDBACK, cmd.confirmation().get("feedback"));

        InvocationNotResumableException late = assertThrows(InvocationNotResumableException.class,
                () -> client.respondToConfirmation(ToolConfirmationResponse.resume("inv-1", "call_1")));
        assertEquals(ErrorCodes.CONFIRMATION_ALREADY_ANSWERED, late.code());
        assertTrue(late.getMessage().contains("TIMEOUT"));
    }

    @Test
    void timedOutEventSurvivesAnImmediateTerminal() throws Exception {
        client = build(Duration.ofMillis(100));
        Session s = start("inv-1", "task-1");
        s.confirm("call_1");
        // 自动拒绝一发出就让服务端立刻结束任务：超时事件不能因为调用结算而丢掉。
        transport.nextResume();
        s.emit(new InvocationEvent.Completed("inv-1", "done"));
        s.call.completion().toCompletableFuture().get(WAIT_SECONDS, TimeUnit.SECONDS);

        s.await(InvocationEvent.ToolConfirmationTimedOut.class);
        assertTrue(s.indexOf(InvocationEvent.ToolConfirmationTimedOut.class)
                        < s.indexOf(InvocationEvent.Completed.class),
                () -> "the timeout notice must arrive before the call completes: " + s.events);
    }

    @Test
    void userAnswerBeforeTimeoutCancelsTheTimer() throws Exception {
        client = build(Duration.ofMillis(150));
        Session s = start("inv-1", "task-1");
        s.confirm("call_1");
        s.await(InvocationEvent.ToolConfirmationRequired.class);
        client.respondToConfirmation(ToolConfirmationResponse.resume("inv-1", "call_1"));
        transport.nextResume();
        TimeUnit.MILLISECONDS.sleep(400);
        assertTrue(transport.resumes.isEmpty());
        assertEquals(0, s.count(InvocationEvent.ToolConfirmationTimedOut.class));
    }

    @Test
    void withoutTimeoutNothingIsSubmittedAutomatically() throws Exception {
        client = build(null);
        Session s = start("inv-1", "task-1");
        s.confirm("call_1");
        s.await(InvocationEvent.ToolConfirmationRequired.class);
        assertTrue(transport.resumes.poll(300, TimeUnit.MILLISECONDS) == null);
    }

    @Test
    void failedTimeoutSubmissionIsDiagnosed() throws Exception {
        transport.resumeResult = () -> CompletableFuture.failedFuture(new IllegalStateException("task is gone"));
        client = build(Duration.ofMillis(50));
        Session s = start("inv-1", "task-1");
        s.confirm("call_1");
        InvocationEvent.ProtocolDiagnostic diagnostic = s.awaitMatching(InvocationEvent.ProtocolDiagnostic.class,
                d -> ErrorCodes.CONFIRMATION_TIMEOUT_SUBMIT_FAILED.equals(d.code()));
        assertTrue(diagnostic.message().contains("task is gone"));
    }

    @Test
    void failedSubmissionStaysAnsweredWhenServerCannotBeChecked() throws Exception {
        transport.resumeResult = () -> CompletableFuture.failedFuture(new IllegalStateException("task is terminal"));
        client = build(null);
        Session s = start("inv-1", "task-1");
        s.confirm("call_1");
        s.await(InvocationEvent.ToolConfirmationRequired.class);

        CompletableFuture<Void> submitted = client.respondToConfirmation(
                ToolConfirmationResponse.resume("inv-1", "call_1")).toCompletableFuture();
        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> submitted.get(WAIT_SECONDS, TimeUnit.SECONDS));
        assertTrue(failure.getCause().getMessage().contains("task is terminal"));
        InvocationNotResumableException again = assertThrows(InvocationNotResumableException.class,
                () -> client.respondToConfirmation(ToolConfirmationResponse.resume("inv-1", "call_1")));
        assertEquals(ErrorCodes.CONFIRMATION_ALREADY_ANSWERED, again.code());
        assertFalse(s.call.completion().toCompletableFuture().isDone(), "a failed submission keeps the call open");
    }

    @Test
    void failedSubmissionIsReopenedWhenTheServerStillWaits() throws Exception {
        transport.resumeResult = () -> CompletableFuture.failedFuture(new IllegalStateException("connect refused"));
        transport.taskSnapshot = stillWaiting("call_1");
        client = build(null);
        Session s = start("inv-1", "task-1");
        s.confirm("call_1");
        s.await(InvocationEvent.ToolConfirmationRequired.class);

        CompletableFuture<Void> submitted = client.respondToConfirmation(
                ToolConfirmationResponse.resume("inv-1", "call_1")).toCompletableFuture();
        assertThrows(ExecutionException.class, () -> submitted.get(WAIT_SECONDS, TimeUnit.SECONDS));
        transport.nextResume();
        s.awaitCount(InvocationEvent.ToolConfirmationRequired.class, 2);

        transport.resumeResult = CompletableFuture::new;
        client.respondToConfirmation(ToolConfirmationResponse.reject("inv-1", "call_1", "换个办法"));
        assertEquals("reject", transport.nextResume().confirmation().get("action"));
    }

    @Test
    void staleDuplicateAfterSubmissionIsIgnored() throws Exception {
        client = build(null);
        Session s = start("inv-1", "task-1");
        s.confirm("call_1");
        s.await(InvocationEvent.ToolConfirmationRequired.class);
        CompletableFuture<Void> submitted = client.respondToConfirmation(
                ToolConfirmationResponse.resume("inv-1", "call_1")).toCompletableFuture();
        transport.nextResume();

        s.confirm("call_1");
        s.awaitCount(InvocationEvent.ToolConfirmationRequired.class, 1);
        assertFalse(submitted.isDone());
    }

    @Test
    void sameCallAskedAgainAfterProgressIsDeliveredAgain() throws Exception {
        client = build(null);
        Session s = start("inv-1", "task-1");
        s.confirm("call_1");
        s.await(InvocationEvent.ToolConfirmationRequired.class);
        client.respondToConfirmation(ToolConfirmationResponse.resume("inv-1", "call_1"));
        transport.nextResume();

        s.emit(new InvocationEvent.StatusChanged("inv-1", TaskState.WORKING, false));
        s.emit(new InvocationEvent.StatusChanged("inv-1", TaskState.INPUT_REQUIRED, false));
        s.confirm("call_1");
        s.awaitCount(InvocationEvent.ToolConfirmationRequired.class, 2);
        client.respondToConfirmation(ToolConfirmationResponse.resume("inv-1", "call_1"));
        assertEquals("allow", transport.nextResume().confirmation().get("action"));
    }

    @Test
    void submissionResponseStillAskingReopensTheConfirmation() throws Exception {
        transport.resumeResult = () -> CompletableFuture.completedFuture(stillWaiting("call_1"));
        client = build(null);
        Session s = start("inv-1", "task-1");
        s.confirm("call_1");
        s.await(InvocationEvent.ToolConfirmationRequired.class);
        client.respondToConfirmation(ToolConfirmationResponse.resume("inv-1", "call_1"));
        transport.nextResume();
        s.awaitCount(InvocationEvent.ToolConfirmationRequired.class, 2);
    }

    @Test
    void cancelEndsTheInvocationAsCanceled() throws Exception {
        client = build(null);
        Session s = start("inv-1", "task-1");
        s.confirm("call_1");
        s.await(InvocationEvent.ToolConfirmationRequired.class);
        client.respondToConfirmation(ToolConfirmationResponse.cancel("inv-1", "call_1", "算了"));
        assertEquals("cancel", transport.nextResume().confirmation().get("action"));

        s.emit(new InvocationEvent.StatusChanged("inv-1", TaskState.CANCELED, true));
        InvocationSnapshot done = s.call.completion().toCompletableFuture().get(WAIT_SECONDS, TimeUnit.SECONDS);
        assertEquals(TaskState.CANCELED, done.state());
        assertTrue(done.pendingConfirmations().isEmpty());
        InvocationNotResumableException again = assertThrows(InvocationNotResumableException.class,
                () -> client.respondToConfirmation(ToolConfirmationResponse.cancel("inv-1", "call_1", null)));
        assertEquals(ErrorCodes.CONFIRMATION_ALREADY_ANSWERED, again.code());
    }

    @Test
    void queriedSnapshotRecoversOnlyUnseenConfirmations() throws Exception {
        client = build(null);
        Session s = start("inv-1", "task-1");
        s.confirm("call_1");
        s.await(InvocationEvent.ToolConfirmationRequired.class);
        transport.taskSnapshot = new InvocationSnapshot("task-1", TaskState.INPUT_REQUIRED, false, "task-1",
                null, null, null, null, null, null,
                List.of(Confirmations.sample("call_1"), Confirmations.sample("call_2")));

        InvocationSnapshot queried = client.getInvocation("inv-1").toCompletableFuture()
                .get(WAIT_SECONDS, TimeUnit.SECONDS);

        assertEquals("inv-1", queried.invocationRef());
        assertEquals(2, queried.pendingConfirmations().size());
        s.awaitCount(InvocationEvent.ToolConfirmationRequired.class, 2);
        assertEquals(List.of("call_1", "call_2"), s.events.stream()
                .flatMap(e -> e instanceof InvocationEvent.ToolConfirmationRequired r
                        ? java.util.stream.Stream.of(r.confirmation().toolCallId())
                        : java.util.stream.Stream.empty())
                .toList());
        assertFalse(s.call.completion().toCompletableFuture().isDone(), "confirmation keeps the call open");
    }

    @Test
    void stalledConsumerDoesNotBlockTimeoutsOfOtherInvocations() throws Exception {
        client = build(Duration.ofSeconds(2));
        Session stalled = start("inv-a", "task-a", false);
        stalled.confirm("call_1");
        // 先把业务事件缓冲灌满：投递侧一旦阻塞，共享计时线程就再也走不动。
        AtomicInteger flooded = new AtomicInteger();
        AtomicBoolean flooding = new AtomicBoolean(true);
        ExecutorService pool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        pool.execute(() -> {
            while (flooding.get()) {
                stalled.emit(new InvocationEvent.ContentDelta("inv-a", "x"));
                flooded.incrementAndGet();
            }
        });
        try {
            awaitSaturation(flooded);

            assertEquals("reject", transport.nextResume().confirmation().get("action"),
                    "the stalled invocation still submits its automatic reject");

            Session healthy = start("inv-b", "task-b");
            healthy.confirm("call_1");
            healthy.await(InvocationEvent.ToolConfirmationTimedOut.class);
            assertEquals("reject", transport.nextResume().confirmation().get("action"));
        } finally {
            // 协作式收尾：先置停止标志，再放开消费让被阻塞的投递返回，灌注任务自行退出。
            flooding.set(false);
            stalled.resumeConsuming();
            pool.shutdown();
            assertTrue(pool.awaitTermination(WAIT_SECONDS, TimeUnit.SECONDS), "flooding task did not stop");
        }
    }

    /**
     * 等到投递真的被积压挡住：计数连续 300ms 不再增长。
     *
     * @param flooded 已投递事件数
     * @throws InterruptedException 等待被中断
     */
    private static void awaitSaturation(AtomicInteger flooded) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        int last = -1;
        while (System.nanoTime() < deadline) {
            int current = flooded.get();
            if (current > 0 && current == last) {
                return;
            }
            last = current;
            TimeUnit.MILLISECONDS.sleep(300);
        }
        throw new AssertionError("the business event buffer never filled up");
    }

    @Test
    void submissionFailsWhenTheCallEndsBeforeAnyProgress() throws Exception {
        client = build(null);
        Session s = start("inv-1", "task-1");
        s.confirm("call_1");
        s.await(InvocationEvent.ToolConfirmationRequired.class);
        CompletableFuture<Void> submitted = client.respondToConfirmation(
                ToolConfirmationResponse.resume("inv-1", "call_1")).toCompletableFuture();
        transport.nextResume();

        s.upstream.closeExceptionally(new java.io.IOException("connection reset"));

        ExecutionException failure = assertThrows(ExecutionException.class,
                () -> submitted.get(WAIT_SECONDS, TimeUnit.SECONDS));
        assertTrue(failure.getCause().getMessage().contains("connection reset"));
    }

    @Test
    void submissionCompletesWhenTheCallReachesATerminalState() throws Exception {
        client = build(null);
        Session s = start("inv-1", "task-1");
        s.confirm("call_1");
        s.await(InvocationEvent.ToolConfirmationRequired.class);
        CompletableFuture<Void> submitted = client.respondToConfirmation(
                ToolConfirmationResponse.cancel("inv-1", "call_1", null)).toCompletableFuture();
        transport.nextResume();

        s.emit(new InvocationEvent.StatusChanged("inv-1", TaskState.CANCELED, true));
        submitted.get(WAIT_SECONDS, TimeUnit.SECONDS);
    }

    @Test
    void builderRejectsNonPositiveTimeout() {
        assertThrows(IllegalArgumentException.class,
                () -> AgentClients.builder().toolConfirmationTimeout(Duration.ZERO));
        assertThrows(IllegalArgumentException.class,
                () -> AgentClients.builder().toolConfirmationTimeout(Duration.ofSeconds(-1)));
    }

    private static InvocationSnapshot stillWaiting(String toolCallId) {
        return new InvocationSnapshot("task-1", TaskState.INPUT_REQUIRED, false, "task-1",
                null, null, null, null, null, null, List.of(Confirmations.sample(toolCallId)));
    }

    private AgentClient build(Duration timeout) {
        return AgentClients.builder().transport(transport).toolConfirmationTimeout(timeout).build();
    }

    private Session start(String invocationRef, String taskRef) throws Exception {
        return start(invocationRef, taskRef, true);
    }

    /**
     * 发起一次调用并订阅事件。
     *
     * @param invocationRef 调用句柄
     * @param taskRef 任务引用
     * @param consuming 业务订阅者是否持续消费；false 表示只取一条后不再拉取（慢消费者）
     * @return 会话
     * @throws Exception 等待受理超时
     */
    private Session start(String invocationRef, String taskRef, boolean consuming) throws Exception {
        InvocationCall call = client.invoke(InvocationRequest.runtimeBuilder()
                .invocationId(invocationRef)
                .conversationId("conv-" + invocationRef)
                .mode(InvocationMode.STREAMING)
                .input("run")
                .build());
        Session s = new Session(call, transport.publisher(invocationRef));
        s.consuming = consuming;
        call.events().subscribe(s);
        s.emit(new InvocationEvent.Accepted(invocationRef, taskRef, "conv-" + invocationRef));
        call.accepted().toCompletableFuture().get(WAIT_SECONDS, TimeUnit.SECONDS);
        return s;
    }

    /**
     * 一次调用的上游发布者与下游事件记录。
     */
    private static final class Session implements Flow.Subscriber<InvocationEvent> {
        final InvocationCall call;
        final SubmissionPublisher<InvocationEvent> upstream;
        final List<InvocationEvent> events = new CopyOnWriteArrayList<>();
        volatile boolean consuming = true;
        private volatile Flow.Subscription subscription;

        Session(InvocationCall call, SubmissionPublisher<InvocationEvent> upstream) {
            this.call = call;
            this.upstream = upstream;
        }

        void emit(InvocationEvent event) {
            upstream.submit(event);
        }

        void confirm(String toolCallId) {
            emit(new InvocationEvent.ToolConfirmationRequired(call.invocationRef(),
                    Confirmations.sample(toolCallId)));
        }

        <T extends InvocationEvent> T await(Class<T> type) throws InterruptedException {
            return awaitMatching(type, e -> true);
        }

        <T extends InvocationEvent> T awaitMatching(Class<T> type, Predicate<T> filter)
                throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
            while (System.nanoTime() < deadline) {
                for (InvocationEvent e : events) {
                    if (type.isInstance(e) && filter.test(type.cast(e))) {
                        return type.cast(e);
                    }
                }
                TimeUnit.MILLISECONDS.sleep(10);
            }
            throw new AssertionError("no " + type.getSimpleName() + " in " + events);
        }

        void awaitCount(Class<? extends InvocationEvent> type, int expected) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
            while (System.nanoTime() < deadline && count(type) < expected) {
                TimeUnit.MILLISECONDS.sleep(10);
            }
            TimeUnit.MILLISECONDS.sleep(50);
            assertEquals(expected, count(type), () -> "events: " + events);
        }

        int indexOf(Class<? extends InvocationEvent> type) {
            for (int i = 0; i < events.size(); i++) {
                if (type.isInstance(events.get(i))) {
                    return i;
                }
            }
            return Integer.MAX_VALUE;
        }

        long count(Class<? extends InvocationEvent> type) {
            return events.stream().filter(type::isInstance).count();
        }

        void resumeConsuming() {
            Flow.Subscription s = subscription;
            consuming = true;
            if (s != null) {
                s.request(Long.MAX_VALUE);
            }
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(consuming ? Long.MAX_VALUE : 1);
        }

        @Override
        public void onNext(InvocationEvent item) {
            events.add(item);
        }

        @Override
        public void onError(Throwable throwable) {
            // 测试只关心事件。
        }

        @Override
        public void onComplete() {
            // 测试只关心事件。
        }
    }

    /**
     * 可控的假传输：每个调用一个发布者，记录续跑指令。
     */
    private static final class FakeTransport implements TransportProvider {
        final Map<String, SubmissionPublisher<InvocationEvent>> publishers = new ConcurrentHashMap<>();
        final BlockingQueue<ResumeCommand> resumes = new LinkedBlockingQueue<>();
        volatile java.util.function.Supplier<CompletableFuture<InvocationSnapshot>> resumeResult =
                CompletableFuture::new;
        volatile InvocationSnapshot taskSnapshot;

        SubmissionPublisher<InvocationEvent> publisher(String invocationRef) {
            return publishers.computeIfAbsent(invocationRef, k -> new SubmissionPublisher<>());
        }

        ResumeCommand nextResume() throws InterruptedException {
            ResumeCommand cmd = resumes.poll(WAIT_SECONDS, TimeUnit.SECONDS);
            if (cmd == null) {
                throw new AssertionError("no resume command was sent");
            }
            return cmd;
        }

        @Override
        public Flow.Publisher<InvocationEvent> createAndStream(CreateCommand command) {
            return publisher(command.invocationRef());
        }

        @Override
        public CompletionStage<InvocationSnapshot> getTask(String taskRef, String credentialToken) {
            return CompletableFuture.completedFuture(taskSnapshot);
        }

        @Override
        public CompletionStage<InvocationSnapshot> resumeToolResult(ResumeCommand command) {
            resumes.add(command);
            return resumeResult.get();
        }

        @Override
        public void close() {
            publishers.values().forEach(SubmissionPublisher::close);
        }
    }
}
