/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.e2a;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.openjiuwen.service.spec.lifecycle.AgentReadiness;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;
import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.concurrent.Threads;
import com.openjiuwen.swarm.common.session.FileSessionStore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Path;
import java.security.Principal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Concurrency tests for {@link E2AWireHandler} verifying the bounded-send backpressure
 * guarantees added to fix WebSocket ping/pong timeouts under LLM chunk bursts.
 *
 * <p>These tests do NOT require an embedded Tomcat — they exercise
 * {@link E2AWireHandler#sendJson} indirectly through {@code handleTextMessage} with
 * a mock {@link WebSocketSession} that can be configured to block or count frames.
 */
class E2AWireHandlerConcurrencyTest {

    @TempDir
    Path temporaryDirectory;

    /**
     * Many concurrent sendJson calls through the decorator must complete; the prior
     * {@code synchronized(session)} implementation serialized them through one
     * {@link WebSocketSession#sendMessage} call that could starve Tomcat's pong loop.
     */
    @Test
    void concurrentSendJsonDoesNotDeadlock() throws Exception {
        SlowingSession slowing = new SlowingSession(10 /* ms per send */);
        E2AWireHandler handler = handlerWith(slowing);
        ExecutorService senders = Threads.newFixedDaemonExecutor("e2a-test-sender-", 16);
        try {
            int total = 64;
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(total);
            List<CompletableFuture<Void>> futures = new ArrayList<>();
            for (int i = 0; i < total; i++) {
                final int idx = i;
                futures.add(CompletableFuture.runAsync(() -> {
                    try {
                        start.await();
                        handler.handleTextMessage(slowing,
                                new TextMessage(frame("req-" + idx)));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    } finally {
                        done.countDown();
                    }
                }, senders));
            }
            start.countDown();
            // The decorator intentionally serializes writes. This bound leaves ample
            // room for the expected 640ms drain while still detecting a deadlock.
            assertThat(done.await(10, TimeUnit.SECONDS))
                    .as("all concurrent sends must complete within 10s")
                    .isTrue();
            assertThat(slowing.sendCount.get()).isPositive();
        } finally {
            senders.shutdownNow();
        }
    }

    /**
     * When the underlying socket blocks beyond the send time limit, the decorator
     * must surface a {@link org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator}
     * failure instead of hanging the WS I/O thread. We verify the connection is closed.
     */
    @Test
    void sendTimeLimitKicksInWhenSocketBlocksForever() throws Exception {
        ForeverBlockingSession blocking = new ForeverBlockingSession();
        E2AWireHandler handler = handlerWith(blocking);
        ExecutorService connectionExecutor = Threads.newFixedDaemonExecutor("e2a-test-connection-", 1);
        try {
            CompletableFuture<Void> connection = CompletableFuture.runAsync(() -> {
                try {
                    handler.afterConnectionEstablished(blocking);
                } catch (Exception error) {
                    throw new IllegalStateException("connection acknowledgement failed", error);
                }
            }, connectionExecutor);
            assertThat(blocking.sendEntered.await(2, TimeUnit.SECONDS)).isTrue();

            await().pollDelay(Duration.ofMillis(E2AWireHandler.DECORATOR_SEND_TIME_LIMIT_MS + 100L))
                    .atMost(Duration.ofMillis(E2AWireHandler.DECORATOR_SEND_TIME_LIMIT_MS + 5000L))
                    .until(() -> true);
            handler.handleTextMessage(blocking, new TextMessage(frame("timeout-check")));

            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(blocking.closed.get())
                    .as("connection must be closed after send time limit expires")
                    .isTrue());
            connection.get(5, TimeUnit.SECONDS);
        } finally {
            blocking.releaseSend.countDown();
            connectionExecutor.shutdownNow();
        }
    }

    private E2AWireHandler handlerWith(WebSocketSession session) {
        E2ARequestDispatcher dispatcher = new E2ARequestDispatcher(
                provider((ServeOrchestrator) null), provider((AgentReadiness) null),
                new FileSessionStore(temporaryDirectory), () -> true,
                synchronousExecutor());
        return new E2AWireHandler(provider((ServeOrchestrator) null), provider((AgentReadiness) null),
                provider((com.openjiuwen.swarm.common.extensions.ExtensionRegistry) null),
                dispatcher, synchronousExecutor(), /* wrapSessions */ true);
    }

    private static ExecutorService synchronousExecutor() {
        return new java.util.concurrent.AbstractExecutorService() {
            @Override public void shutdown() { }
            @Override public List<Runnable> shutdownNow() { return List.of(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return true; }
            @Override public boolean awaitTermination(long t, TimeUnit u) { return true; }
            @Override public void execute(Runnable command) { command.run(); }
        };
    }

    private static String frame(String requestId) {
        return Json.stringify(Map.of(
                "protocol_version", "1.0", "request_id", requestId, "channel", "web",
                "session_id", "session-1", "user_id", "alice", "method", "session.create",
                "is_stream", false, "params", Map.of("create_token", "t",
                        "mode", "agent", "work_mode", "work")));
    }

    private static <T> ObjectProvider<T> provider(T value) {
        return new ObjectProvider<>() {
            @Override public T getObject() { return value;
            }
            @Override public T getIfAvailable() { return value;
            }
        };
    }

    /** Session that waits {@code delayMs} per send to simulate a slow downstream. */
    private static final class SlowingSession extends BaseSocketSession {
        private final int delayMs;
        private final AtomicInteger sendCount = new AtomicInteger();
        SlowingSession(int delayMs) {
            super("ws-slowing");
            this.delayMs = delayMs;
        }
        @Override public synchronized void sendMessage(org.springframework.web.socket.WebSocketMessage<?> message)
                throws IOException {
            try {
                new CountDownLatch(1).await(delayMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            }
            sendCount.incrementAndGet();
            super.sendMessage(message);
        }
    }

    /** Session that blocks forever on sendMessage to exercise the send time limit. */
    private static final class ForeverBlockingSession extends BaseSocketSession {
        private final AtomicBoolean closed = new AtomicBoolean();
        private final CountDownLatch sendEntered = new CountDownLatch(1);
        private final CountDownLatch releaseSend = new CountDownLatch(1);

        ForeverBlockingSession() { super("ws-blocking"); }

        @Override
        public void sendMessage(org.springframework.web.socket.WebSocketMessage<?> message) throws IOException {
            sendEntered.countDown();
            try {
                releaseSend.await();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", ie);
            }
        }

        @Override
        public void close() {
            closed.set(true);
            releaseSend.countDown();
            super.close();
        }

        @Override
        public void close(CloseStatus status) {
            closed.set(true);
            releaseSend.countDown();
            super.close(status);
        }

        @Override
        public boolean isOpen() {
            return !closed.get();
        }
    }

    /** Minimal {@link WebSocketSession} base implementation for tests. */
    private abstract static class BaseSocketSession implements WebSocketSession {
        private final String id;
        protected BaseSocketSession(String id) { this.id = id; }
        @Override public String getId() { return id; }
        @Override public URI getUri() { return URI.create("ws://127.0.0.1/ws"); }
        @Override public org.springframework.http.HttpHeaders getHandshakeHeaders() {
            return org.springframework.http.HttpHeaders.EMPTY;
        }
        @Override public Map<String, Object> getAttributes() { return Map.of(); }
        @Override public Principal getPrincipal() { return null; }
        @Override public InetSocketAddress getLocalAddress() { return null; }
        @Override public InetSocketAddress getRemoteAddress() { return null; }
        @Override public String getAcceptedProtocol() { return ""; }
        @Override public void setTextMessageSizeLimit(int messageSizeLimit) { }
        @Override public int getTextMessageSizeLimit() { return 65536; }
        @Override public void setBinaryMessageSizeLimit(int messageSizeLimit) { }
        @Override public int getBinaryMessageSizeLimit() { return 65536; }
        @Override public List<org.springframework.web.socket.WebSocketExtension> getExtensions() {
            return List.of();
        }
        @Override public void sendMessage(org.springframework.web.socket.WebSocketMessage<?> message)
                throws IOException { /* default no-op */ }
        @Override public boolean isOpen() { return true; }
        @Override public void close() { }
        @Override public void close(CloseStatus status) { }
    }
}
