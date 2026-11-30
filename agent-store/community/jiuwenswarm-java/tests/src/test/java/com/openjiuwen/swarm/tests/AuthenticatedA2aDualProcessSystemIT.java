package com.openjiuwen.swarm.tests;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.controller.a2a.client.A2APropagationHeaderRegistry;
import com.openjiuwen.service.app.controller.a2a.client.A2ARemoteAgentClient;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamMemberTransport;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamPermissionScope;
import com.openjiuwen.swarm.server.team.AgentRuntimeA2aMemberTransport;
import com.openjiuwen.swarm.server.team.RemoteMemberLifecycleManager;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.AgentProvider;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/** System contract for authenticated A2A across separate caller and callee JVMs. */
@Tag("system-test")
class AuthenticatedA2aDualProcessSystemIT {
    private static final String TOKEN_ENV = "JIUWENSWARM_A2A_TEST_TOKEN";
    private static final String TOKEN_HEADER = "X-A2A-Token";
    private static final HttpClient HEALTH_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(500)).build();

    @TempDir
    Path temporaryDirectory;

    @Test
    void runtimeClientFailsClosedThenCallsAuthenticatedRemoteProcess() throws Exception {
        String token = UUID.randomUUID().toString();
        Path readyFile = temporaryDirectory.resolve("callee.ready");
        Path childLog = temporaryDirectory.resolve("callee.log");
        Process callee = startCallee(token, readyFile, childLog);
        try {
            await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(100)).untilAsserted(() -> {
                assertThat(callee.isAlive()).as(readLog(childLog)).isTrue();
                assertThat(readyFile).exists();
            });
            int port = Integer.parseInt(Files.readString(readyFile).strip());
            A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
            registry.register("secured-remote", card(port), 5, false);
            A2ARemoteAgentClient client = new A2ARemoteAgentClient(registry, 2);
            try {
                try (var ignored = A2APropagationHeaderRegistry.registerProvider(
                        request -> Map.of(TOKEN_HEADER, "incorrect-token"))) {
                    assertThatThrownBy(() -> client.callOutcome(call(), noEvents()).get(8, TimeUnit.SECONDS))
                            .hasCauseInstanceOf(RuntimeException.class);
                }
                try (var ignored = A2APropagationHeaderRegistry.registerProvider(
                        request -> Map.of(TOKEN_HEADER, token))) {
                    var outcome = client.callOutcome(call(), noEvents()).get(8, TimeUnit.SECONDS);
                    assertThat(outcome.result()).isEqualTo("authenticated:ping");
                }
            } finally {
                client.shutdown();
            }
        } finally {
            stop(callee);
        }
    }

    @Test
    void remoteLifecyclePinsReplacementAndReconnectsAfterProcessRestart() throws Exception {
        String token = UUID.randomUUID().toString();
        Path firstReady = temporaryDirectory.resolve("first.ready");
        Path firstLog = temporaryDirectory.resolve("first.log");
        Path firstStarted = temporaryDirectory.resolve("first.started");
        Process first = startCallee(token, "remote-v1", firstReady, firstLog, firstStarted);
        Process second = null;
        Process third = null;
        try {
            int firstPort = awaitPort(first, firstReady, firstLog);
            A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
            A2ARemoteAgentClient client = new A2ARemoteAgentClient(registry, 4);
            AtomicReference<RemoteMemberLifecycleManager.Registration> discovered = new AtomicReference<>(
                    registration(firstPort, "v1"));
            AtomicInteger discoveryCalls = new AtomicInteger();
            RemoteMemberLifecycleManager.Bootstrapper bootstrapper = name -> {
                discoveryCalls.incrementAndGet();
                RemoteMemberLifecycleManager.Registration current = discovered.get();
                return current == null
                        ? CompletableFuture.failedFuture(new IllegalStateException("remote process unavailable"))
                        : CompletableFuture.completedFuture(current);
            };
            RemoteMemberLifecycleManager.Settings settings = new RemoteMemberLifecycleManager.Settings(
                    Duration.ofMillis(100), Duration.ofMillis(50), 2);
            try (RemoteMemberLifecycleManager lifecycle = new RemoteMemberLifecycleManager(
                    registry, AuthenticatedA2aDualProcessSystemIT::probeCard, settings);
                    var headers = A2APropagationHeaderRegistry.registerProvider(
                            request -> Map.of(TOKEN_HEADER, token))) {
                AgentRuntimeA2aMemberTransport transport = new AgentRuntimeA2aMemberTransport(
                        client, registry, lifecycle);
                assertThat(lifecycle.bootstrap("secured-remote", bootstrapper).get(5, TimeUnit.SECONDS).status())
                        .isEqualTo(RemoteMemberLifecycleManager.Status.CONNECTED);

                CompletableFuture<TeamMemberTransport.Outcome> oldGeneration = transport.invoke(
                        teamRequest("hold", "stable-context"), ignored -> { });
                await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(firstStarted).exists());

                Path secondReady = temporaryDirectory.resolve("second.ready");
                Path secondLog = temporaryDirectory.resolve("second.log");
                second = startCallee(token, "remote-v2", secondReady, secondLog, null);
                int secondPort = awaitPort(second, secondReady, secondLog);
                discovered.set(registration(secondPort, "v2"));
                long oldGenerationId = lifecycle.snapshot("secured-remote").orElseThrow().generation();
                assertThat(lifecycle.replace("secured-remote", card(secondPort, "v2"), 5, false).generation())
                        .isGreaterThan(oldGenerationId);

                assertThat(oldGeneration.get(8, TimeUnit.SECONDS).result()).startsWith("remote-v1:hold:");
                assertThat(transport.invoke(teamRequest("after-replacement", "stable-context"), ignored -> { })
                        .get(8, TimeUnit.SECONDS).result()).isEqualTo("remote-v2:after-replacement:stable-context");

                discovered.set(null);
                stop(second);
                second = null;
                await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> {
                    RemoteMemberLifecycleManager.Snapshot snapshot = lifecycle.snapshot("secured-remote")
                            .orElseThrow();
                    assertThat(snapshot.status()).isEqualTo(RemoteMemberLifecycleManager.Status.DISCONNECTED);
                    assertThat(snapshot.retries()).isGreaterThan(2);
                });
                assertThatThrownBy(() -> transport.invoke(
                        teamRequest("must-not-run-locally", "stable-context"), ignored -> { })
                        .get(2, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(RemoteMemberLifecycleManager.RemoteLifecycleException.class);

                Path thirdReady = temporaryDirectory.resolve("third.ready");
                Path thirdLog = temporaryDirectory.resolve("third.log");
                third = startCallee(token, "remote-v3", thirdReady, thirdLog, null);
                int thirdPort = awaitPort(third, thirdReady, thirdLog);
                discovered.set(registration(thirdPort, "v3"));
                assertThat(lifecycle.reconnect("secured-remote").get(5, TimeUnit.SECONDS).status())
                        .isEqualTo(RemoteMemberLifecycleManager.Status.CONNECTED);
                assertThat(transport.invoke(teamRequest("resume", "stable-context"), ignored -> { })
                        .get(8, TimeUnit.SECONDS).result()).isEqualTo("remote-v3:resume:stable-context");
                assertThat(discoveryCalls).hasValueGreaterThanOrEqualTo(4);
            } finally {
                client.shutdown();
            }
        } finally {
            stopIfRunning(third);
            stopIfRunning(second);
            stopIfRunning(first);
        }
    }

    @Test
    void remoteTimeoutFailsWithoutLocalFallback() throws Exception {
        String token = UUID.randomUUID().toString();
        Path readyFile = temporaryDirectory.resolve("timeout.ready");
        Path childLog = temporaryDirectory.resolve("timeout.log");
        Process callee = startCallee(token, "timeout-remote", readyFile, childLog, null);
        try {
            int port = awaitPort(callee, readyFile, childLog);
            A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
            registry.register("secured-remote", card(port, "timeout"), 1, false);
            A2ARemoteAgentClient client = new A2ARemoteAgentClient(registry, 2);
            RemoteMemberLifecycleManager.Settings settings = new RemoteMemberLifecycleManager.Settings(
                    Duration.ofSeconds(10), Duration.ofMillis(50), 0);
            try (RemoteMemberLifecycleManager lifecycle = new RemoteMemberLifecycleManager(
                    registry, entry -> CompletableFuture.completedFuture(true), settings);
                    var headers = A2APropagationHeaderRegistry.registerProvider(
                            request -> Map.of(TOKEN_HEADER, token))) {
                lifecycle.observe("secured-remote");
                AgentRuntimeA2aMemberTransport transport = new AgentRuntimeA2aMemberTransport(
                        client, registry, lifecycle);

                assertThatThrownBy(() -> transport.invoke(
                        teamRequest("timeout", "timeout-context"), ignored -> { }).get(5, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(java.util.concurrent.TimeoutException.class);
                assertThat(lifecycle.snapshot("secured-remote").orElseThrow().status())
                        .isEqualTo(RemoteMemberLifecycleManager.Status.DISCONNECTED);
            } finally {
                client.shutdown();
            }
        } finally {
            stopIfRunning(callee);
        }
    }

    private Process startCallee(String token, Path readyFile, Path childLog) throws IOException {
        return startCallee(token, "authenticated", readyFile, childLog, null);
    }

    private Process startCallee(String token, String instance, Path readyFile, Path childLog,
            Path delayStartedFile) throws IOException {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> command = new java.util.ArrayList<>(List.of(java, "-cp", classpath,
                CalleeMain.class.getName(), "--server.port=0", "--a2a-test-ready-file=" + readyFile,
                "--a2a-test-instance=" + instance));
        if (delayStartedFile != null) {
            command.add("--a2a-test-delay-started-file=" + delayStartedFile);
        }
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.environment().put(TOKEN_ENV, token);
        builder.redirectErrorStream(true);
        builder.redirectOutput(childLog.toFile());
        return builder.start();
    }

    private static void stop(Process process) throws InterruptedException {
        process.destroy();
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
        }
    }

    private static void stopIfRunning(Process process) throws InterruptedException {
        if (process != null) {
            stop(process);
        }
    }

    private static int awaitPort(Process process, Path readyFile, Path childLog) throws IOException {
        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(100)).untilAsserted(() -> {
            assertThat(process.isAlive()).as(readLog(childLog)).isTrue();
            assertThat(readyFile).exists();
        });
        return Integer.parseInt(Files.readString(readyFile).strip());
    }

    private static String readLog(Path path) {
        try {
            return Files.exists(path) ? Files.readString(path) : "callee has not produced a log";
        } catch (IOException error) {
            return "unable to read callee log";
        }
    }

    private static RemoteCall call() {
        return new RemoteCall("secured-remote", "ping", null, null, Map.of(), Map.of(), false);
    }

    private static RemoteAgentCaller.EventObserver noEvents() {
        return new RemoteAgentCaller.EventObserver() {
            @Override
            public void onStatus(TaskStatusUpdateEvent event) {
            }

            @Override
            public void onArtifact(TaskArtifactUpdateEvent event) {
            }
        };
    }

    private static AgentCard card(int port) {
        return card(port, "1.0");
    }

    private static AgentCard card(int port, String version) {
        String endpoint = "http://127.0.0.1:" + port + "/a2a";
        return AgentCard.builder().name("secured-remote").description("authenticated system-test remote")
                .provider(new AgentProvider("", "")).version(version)
                .capabilities(new AgentCapabilities(false, false, false, List.of()))
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of())
                .securitySchemes(Collections.emptyMap()).securityRequirements(List.of())
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", endpoint, null, "1.0"))).url(endpoint)
                .preferredTransport("JSONRPC").additionalInterfaces(List.of()).build();
    }

    private static RemoteMemberLifecycleManager.Registration registration(int port, String version) {
        return new RemoteMemberLifecycleManager.Registration(card(port, version), 5, false);
    }

    private static CompletableFuture<Boolean> probeCard(
            com.openjiuwen.service.app.a2a.catalog.RemoteAgentEntry entry) {
        URI endpoint = URI.create(entry.card().url());
        URI cardUri = URI.create(endpoint.getScheme() + "://" + endpoint.getAuthority()
                + "/.well-known/agent-card.json");
        HttpRequest request = HttpRequest.newBuilder(cardUri).timeout(Duration.ofMillis(500)).GET().build();
        return HEALTH_CLIENT.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                .thenApply(response -> response.statusCode() >= 200 && response.statusCode() < 300)
                .exceptionally(error -> false);
    }

    private static TeamMemberTransport.Request teamRequest(String prompt, String remoteContextId) {
        return new TeamMemberTransport.Request("session-system", "tenant-system", "team-system", "task-parent",
                "member-remote", UUID.randomUUID().toString(), UUID.randomUUID().toString(), prompt,
                "secured-remote", remoteContextId, "", Set.of(),
                new TeamPermissionScope(Set.of(), Set.of(), Set.of(), Set.of(), Set.of("a2a-test"),
                        Set.of(), Set.of()), Map.of("system_test", true));
    }

    /** Child-JVM entry point. The Spring web server keeps this process alive. */
    public static final class CalleeMain {
        private CalleeMain() {
        }

        public static void main(String[] args) {
            new SpringApplicationBuilder(CalleeApplication.class)
                    .properties("server.port=0", "spring.application.name=authenticated-a2a-callee",
                            "spring.main.banner-mode=off")
                    .run(args);
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @ComponentScan(basePackages = {"com.openjiuwen.service.app.controller",
            "com.openjiuwen.service.app.lifecycle"})
    public static class CalleeApplication {
        @Bean
        @Primary
        AgentHandler authenticatedHandler(Environment environment) {
            return new AgentHandler() {
                @Override
                public QueryResponse query(ServeRequest request) {
                    delayWhenRequested(environment, request.lastUserQuery());
                    String instance = environment.getProperty("a2a-test-instance", "authenticated");
                    String content = "authenticated".equals(instance)
                            ? instance + ":" + request.lastUserQuery()
                            : instance + ":" + request.lastUserQuery() + ":" + request.getConversationId();
                    return new QueryResponse(Map.of("role", "assistant", "content", content),
                            request.getConversationId());
                }

                @Override
                public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
                    observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, query(request).getResult()));
                    observer.onComplete();
                }
            };
        }

        @Bean
        FilterRegistrationBean<OncePerRequestFilter> a2aTokenFilter(Environment environment) {
            String expected = environment.getProperty(TOKEN_ENV, "");
            OncePerRequestFilter filter = new OncePerRequestFilter() {
                @Override
                protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                        FilterChain chain) throws ServletException, IOException {
                    String supplied = request.getHeader(TOKEN_HEADER);
                    if (!constantTimeEquals(expected, supplied)) {
                        response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
                        return;
                    }
                    chain.doFilter(request, response);
                }
            };
            FilterRegistrationBean<OncePerRequestFilter> registration = new FilterRegistrationBean<>(filter);
            registration.addUrlPatterns("/a2a", "/a2a/*");
            registration.setOrder(Integer.MIN_VALUE);
            return registration;
        }

        @Bean
        CommandLineRunner readyFile(ServletWebServerApplicationContext context, Environment environment) {
            return args -> {
                String target = environment.getProperty("a2a-test-ready-file", "");
                if (!target.isBlank()) {
                    Files.writeString(Path.of(target), String.valueOf(context.getWebServer().getPort()));
                }
            };
        }

        private static boolean constantTimeEquals(String expected, String supplied) {
            if (expected == null || expected.isBlank() || supplied == null) {
                return false;
            }
            return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                    supplied.getBytes(StandardCharsets.UTF_8));
        }

        private static void delayWhenRequested(Environment environment, String query) {
            if (!"hold".equals(query) && !"timeout".equals(query)) {
                return;
            }
            String target = environment.getProperty("a2a-test-delay-started-file", "");
            if (!target.isBlank()) {
                try {
                    Files.writeString(Path.of(target), "started");
                } catch (IOException error) {
                    throw new IllegalStateException("unable to signal delayed A2A request", error);
                }
            }
            Duration delay = "timeout".equals(query) ? Duration.ofMillis(1500) : Duration.ofMillis(1200);
            long deadline = System.nanoTime() + delay.toNanos();
            long remaining;
            while ((remaining = deadline - System.nanoTime()) > 0 && !Thread.currentThread().isInterrupted()) {
                LockSupport.parkNanos(remaining);
            }
        }
    }
}
