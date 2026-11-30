/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.service.app.hosting.HostedLifecycleCoordinator;
import com.openjiuwen.service.spec.concurrency.ActiveTaskQuery;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionGate;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.a2aproject.sdk.spec.TaskState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Actual HTTP/SDK/admission/dispatch load with deterministic business handlers, not a model benchmark.
 */
class HostedResourceRegressionTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @Test
    @Timeout(120)
    void mixedFourInstanceLoadKeepsGlobalLimitsAndReleasesPermits() throws Exception {
        var baseline = exercise(false);
        var hosted = exercise(true);
        Path directory = Path.of("target", "feat037-resource-evidence");
        Files.createDirectories(directory);
        JSON.writerWithDefaultPrettyPrinter().writeValue(directory.resolve("load-" + UUID.randomUUID() + ".json")
                .toFile(), Map.of("baseline", baseline, "hosted", hosted,
                        "scope", "local deterministic HTTP workload; no production performance threshold"));
    }

    private Map<String, Object> exercise(boolean isHosted) throws Exception {
        var logging = LoggingSystem.get(getClass().getClassLoader());
        var originalRootLevel = logging.getLoggerConfiguration(LoggingSystem.ROOT_LOGGER_NAME).getConfiguredLevel();
        try (var context = new SpringApplicationBuilder(Application.class).web(WebApplicationType.SERVLET)
                .registerShutdownHook(false).properties("server.port=0", "spring.main.banner-mode=off",
                        "spring.application.name=resource-test", "test.hosted=" + isHosted,
                        "openjiuwen.service.concurrency.max-concurrent-tasks=4",
                        "openjiuwen.service.a2a.remote-invocation.max-concurrency=2",
                        "openjiuwen.service.a2a.remote-invocation.max-queue-size=16",
                        "openjiuwen.service.a2a.agent-threads=8", "openjiuwen.service.query.sse.pool-size=8",
                        "logging.level.root=WARN").run()) {
            int port = assertInstanceOf(WebServerApplicationContext.class, context).getWebServer().getPort();
            String base = "http://127.0.0.1:" + port;
            var controls = context.getBean(Controls.class);
            var gate = context.getBean(TaskAdmissionGate.class);
            List<String> ids = isHosted ? List.of("a", "b", "c", "d") : List.of("a", "a", "a", "a");
            saturateAdmission(base, ids, isHosted, context, controls);
            Map<String, Object> metrics = measureLoad(base, ids, isHosted, gate, controls);
            assertThat(controls.peakRemote.get()).isEqualTo(2);
            assertThat(controls.remoteCalls.get()).isEqualTo(16);
            assertThat(context.getBean(ActiveTaskQuery.class).snapshot().getTasks()).isEmpty();
            long shutdownStarted = System.nanoTime();
            if (isHosted) {
                closeWithActiveStreams(base, ids, context, controls);
                assertThat(controls.stopped.get()).isEqualTo(4);
            }
            metrics.put("peakRemote", controls.peakRemote.get());
            metrics.put("finalAdmissionCount", gate.currentCount());
            metrics.put("activeStreamShutdownMillis", (System.nanoTime() - shutdownStarted) / 1_000_000.0);
            metrics.put("activeShutdownExercised", isHosted);
            return metrics;
        } finally {
            logging.setLogLevel(LoggingSystem.ROOT_LOGGER_NAME, originalRootLevel);
        }
    }

    private Map<String, Object> measureLoad(String base, List<String> ids, boolean isHosted,
            TaskAdmissionGate gate, Controls controls) throws Exception {
        long heapBefore = heapUsed();
        int threadsBefore = ManagementFactory.getThreadMXBean().getThreadCount();
        int peakThreads = threadsBefore;
        long peakHeap = heapBefore;
        List<Long> elapsed = new ArrayList<>();
        long started = System.nanoTime();
        // The first batch saturates the shared outbound limit; later batches mix all ingress modes.
        for (int batch = 0; batch < 12; batch++) {
            List<CompletableFuture<Reply>> pending = new ArrayList<>();
            for (int index = 0; index < 4; index++) {
                String kind = batch == 0 || batch % 3 == 0 ? "remote" : batch % 3 == 1 ? "local" : "wait";
                pending.add(send(base, ids.get(index), isHosted, index, kind));
            }
            for (int index = 0; index < pending.size(); index++) {
                Reply reply = pending.get(index).get(20, TimeUnit.SECONDS);
                assertReply(reply, ids.get(index), ids);
                elapsed.add(reply.nanos());
                peakThreads = Math.max(peakThreads, ManagementFactory.getThreadMXBean().getThreadCount());
                peakHeap = Math.max(peakHeap, heapUsed());
            }
            awaitEmpty(gate, controls);
        }
        double seconds = (System.nanoTime() - started) / 1_000_000_000.0;
        elapsed.sort(Long::compareTo);
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("requests", elapsed.size());
        metrics.put("throughputPerSecond", elapsed.size() / seconds);
        metrics.put("p50Millis", elapsed.get(elapsed.size() / 2) / 1_000_000.0);
        metrics.put("p95Millis", elapsed.get((elapsed.size() * 95 - 1) / 100) / 1_000_000.0);
        metrics.put("threadsBefore", threadsBefore);
        metrics.put("peakThreadsSampled", peakThreads);
        metrics.put("heapBeforeBytes", heapBefore);
        metrics.put("peakHeapBytesSampled", peakHeap);
        return metrics;
    }

    private void saturateAdmission(String base, List<String> ids, boolean isHosted,
            ConfigurableApplicationContext context, Controls controls) throws Exception {
        controls.hold = new CountDownLatch(1);
        controls.entered = new CountDownLatch(4);
        List<CompletableFuture<Reply>> pending = new ArrayList<>();
        try {
            for (String id : ids) {
                pending.add(send(base, id, isHosted, 3, "hold"));
            }
            assertThat(controls.entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(context.getBean(TaskAdmissionGate.class).currentCount()).isEqualTo(4);
            assertThat(context.getBean(ActiveTaskQuery.class).snapshot().getTasks()).hasSize(4);
            var rejected = send(base, ids.get(0), isHosted, 3, "local").get(10, TimeUnit.SECONDS);
            assertThat(rejected.status()).isEqualTo(503);
        } finally {
            controls.hold.countDown();
        }
        for (int index = 0; index < pending.size(); index++) {
            assertReply(pending.get(index).get(10, TimeUnit.SECONDS), ids.get(index), ids);
        }
        awaitEmpty(context.getBean(TaskAdmissionGate.class), controls);
    }

    private void closeWithActiveStreams(String base, List<String> ids, ConfigurableApplicationContext context,
            Controls controls) throws Exception {
        controls.hold = new CountDownLatch(1);
        controls.entered = new CountDownLatch(4);
        CountDownLatch streamsReady = new CountDownLatch(4);
        List<InputStream> bodies = new ArrayList<>();
        List<Future<Void>> pending = new ArrayList<>();
        var readers = new ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(4),
                new CustomizableThreadFactory("hosted-sse-test-reader-"), new ThreadPoolExecutor.AbortPolicy());
        try {
            for (String id : ids) {
                var response = client.sendAsync(request(base, id, true, 3, "hold"),
                        HttpResponse.BodyHandlers.ofInputStream()).get(10, TimeUnit.SECONDS);
                bodies.add(response.body());
                assertThat(response.statusCode()).isEqualTo(200);
                pending.add(readers.submit(() -> {
                    consumeShutdownStream(response.body(), streamsReady);
                    return null;
                }));
            }
            assertThat(controls.entered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(streamsReady.await(10, TimeUnit.SECONDS)).as("all four SSE streams established").isTrue();
            context.getBean(HostedLifecycleCoordinator.class).runShutdownPhase();
            // Observe actual business exits and gate release, not merely an empty cancellation registry.
            awaitEmpty(context.getBean(TaskAdmissionGate.class), controls);
            for (var response : pending) {
                response.get(10, TimeUnit.SECONDS);
            }
        } finally {
            controls.hold.countDown();
            try {
                for (InputStream body : bodies) {
                    body.close();
                }
            } finally {
                readers.shutdownNow();
            }
        }
    }

    private static void consumeShutdownStream(InputStream body, CountDownLatch streamsReady) throws Exception {
        try (var reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            boolean hasResult = false;
            boolean isReady = false;
            String line;
            while ((line = reader.readLine()) != null) {
                if (!isReady && line.startsWith("data:")) {
                    hasResult = JSON.readTree(line.substring(5).trim()).hasNonNull("result");
                }
                if (!isReady && line.isEmpty() && hasResult) {
                    streamsReady.countDown();
                    isReady = true;
                }
            }
            assertThat(isReady).as("SSE result received before stream completion").isTrue();
        }
    }

    private CompletableFuture<Reply> send(String base, String id, boolean isHosted, int ingress, String kind)
            throws Exception {
        var request = request(base, id, isHosted, ingress, kind);
        long started = System.nanoTime();
        return client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .thenApply(response -> new Reply(response.statusCode(), response.body(), System.nanoTime() - started));
    }

    private HttpRequest request(String base, String id, boolean isHosted, int ingress, String kind)
            throws Exception {
        String context = UUID.randomUUID().toString();
        Map<String, Object> body;
        String path;
        if (ingress < 2) {
            path = "/v1/query";
            body = new LinkedHashMap<>(Map.of("conversation_id", context, "message", kind, "stream", ingress == 1));
            if (isHosted) {
                body.put("agent_id", id);
            }
        } else {
            path = isHosted ? "/a2a/agents/" + id : "/a2a";
            body = Map.of("jsonrpc", "2.0", "id", context,
                    "method", ingress == 3 ? "SendStreamingMessage" : "SendMessage",
                    "params", Map.of("message", Map.of("role", "ROLE_USER", "messageId", context,
                            "contextId", context, "parts", List.of(Map.of("text", kind)))));
        }
        return HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(
                        JSON.writeValueAsBytes(body))).build();
    }

    private static void assertReply(Reply response, String id, List<String> ids) {
        assertThat(response.status()).as(response.body()).isEqualTo(200);
        assertThat(response.body()).contains("target-" + id + ":");
        ids.stream().filter(other -> !other.equals(id)).distinct()
                .forEach(other -> assertThat(response.body()).doesNotContain("target-" + other + ":"));
    }

    private static void awaitEmpty(TaskAdmissionGate gate, Controls controls) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (gate.currentCount() != 0 || controls.activeHandlers.get() != 0 || controls.activeRemote.get() != 0) {
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(10);
        }
    }

    private static long heapUsed() {
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }

    private record Reply(int status, String body, long nanos) { }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class Application {
        @Bean
        Controls controls() {
            return new Controls();
        }

        @Bean(destroyMethod = "")
        AgentHandler agentHandler(Controls controls) {
            return new LoadHandler("a", controls);
        }

        @Bean
        @ConditionalOnProperty(name = "test.hosted", havingValue = "true")
        HostedAgentDefinitions definitions(@Qualifier("agentHandler") AgentHandler handler, Controls controls) {
            return HostedAgentDefinitions.builder().add("a", handler)
                    .add("b", new LoadHandler("b", controls)).add("c", new LoadHandler("c", controls))
                    .add("d", new LoadHandler("d", controls)).build();
        }

        @Bean
        RemoteAgentCaller remoteAgentCaller(Controls controls) {
            return (call, observer) -> {
                controls.remoteCalls.incrementAndGet();
                int active = controls.activeRemote.incrementAndGet();
                controls.peakRemote.accumulateAndGet(active, Math::max);
                var result = new CompletableFuture<RemoteCallOutcome>();
                controls.scheduler.schedule(() -> {
                    controls.activeRemote.decrementAndGet();
                    result.complete(new RemoteCallOutcome("remote-" + UUID.randomUUID(),
                            TaskState.TASK_STATE_COMPLETED, "COMPLETED", call.message(), null));
                }, 40, TimeUnit.MILLISECONDS);
                return result;
            };
        }
    }

    static final class Controls implements AutoCloseable {
        private final AtomicInteger activeHandlers = new AtomicInteger();
        private final AtomicInteger activeRemote = new AtomicInteger();
        private final AtomicInteger peakRemote = new AtomicInteger();
        private final AtomicInteger remoteCalls = new AtomicInteger();
        private final AtomicInteger stopped = new AtomicInteger();
        private final ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1,
                new CustomizableThreadFactory("resource-test-remote-"));
        private volatile CountDownLatch hold = new CountDownLatch(0);
        private volatile CountDownLatch entered = new CountDownLatch(0);

        @Override
        public void close() {
            hold.countDown();
            scheduler.shutdownNow();
        }
    }

    static final class LoadHandler implements AgentHandler {
        private final String id;
        private final Controls controls;

        LoadHandler(String id, Controls controls) {
            this.id = id;
            this.controls = controls;
        }

        private Map<String, Object> output(ServeRequest request) {
            String marker = "target-" + id + ":" + request.lastUserQuery();
            if ("remote".equals(request.lastUserQuery())) {
                return Map.of("_interrupt", Map.of("type", "__interaction__", "toolCallId", "same-call",
                        "toolName", "remote", "message", marker, "context",
                        Map.of("_interrupt_kind", "a2a_delegate", "agentName", "remote", "resume", false)));
            }
            if ("wait".equals(request.lastUserQuery())) {
                return Map.of("_interrupt", Map.of("type", "__interaction__", "message", marker));
            }
            return Map.of("role", "assistant", "content", marker);
        }

        @Override
        public QueryResponse query(ServeRequest request) {
            return new QueryResponse(output(request), request.getConversationId());
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            controls.activeHandlers.incrementAndGet();
            try {
                if ("hold".equals(request.lastUserQuery())) {
                    controls.entered.countDown();
                    while (!observer.isCancelled()) {
                        // Business execution cooperates with the Runtime cancellation signal.
                        if (controls.hold.await(25, TimeUnit.MILLISECONDS)) {
                            break;
                        }
                    }
                }
                Map<String, Object> payload = output(request);
                if (payload.containsKey("_interrupt")) {
                    observer.onNext(new QueryChunk(QueryChunk.TYPE_INTERRUPT, payload.get("_interrupt")));
                } else {
                    observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, payload));
                }
                observer.onComplete();
            } catch (InterruptedException interrupted) {
                observer.onError(interrupted);
            } finally {
                controls.activeHandlers.decrementAndGet();
            }
        }

        @Override
        public void stop() {
            controls.stopped.incrementAndGet();
        }
    }
}
