/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mockStatic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.TrajectoryLinkAutoConfiguration;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.audit.AuditEventCollector;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.audit.AuditSnapshotStore;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.identity.TraceContextCarrier;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.query.TrajectoryQueryController;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.store.AsyncTrajectoryWriter;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.store.RedisTrajectoryStore;
import com.openjiuwen.service.adapters.common.middleware.redis.JedisPooledRuntimeRedisClient;
import com.openjiuwen.service.app.autoconfigure.A2AAutoConfiguration;
import com.openjiuwen.service.app.autoconfigure.HostedRuntimeAutoConfiguration;
import com.openjiuwen.service.app.hosting.HostedAgentRuntime;
import com.openjiuwen.service.app.hosting.HostedLifecycleCoordinator;
import com.openjiuwen.service.app.hosting.HostedRuntimeCatalog;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.exceptions.JedisConnectionException;

import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Real storage and Spring assembly; no model execution is claimed by this test.
 */
@EnabledIfSystemProperty(named = "feat037.redis.executable", matches = ".+")
class HostedTrajectoryRedisTest {
    private static final String CONVERSATION = "same-conversation";
    private static final String TASK = "same-task";
    private static final String TRACE = "11111111111111111111111111111111";
    private static final String TENANT = "same-tenant";

    private Process server;
    private JedisPooled jedis;
    private Path directory;
    private int port;

    @BeforeEach
    void start() throws Exception {
        Path evidence = Path.of("target", "feat037-trajectory-redis-evidence").toAbsolutePath();
        Files.createDirectories(evidence);
        directory = Files.createTempDirectory(evidence, "run-");
        try (var socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        startServer();
    }

    private void startServer() throws Exception {
        server = new ProcessBuilder(System.getProperty("feat037.redis.executable"), "--bind", "127.0.0.1",
                "--port", String.valueOf(port), "--dir", directory.toString(), "--dbfilename", "trajectory.rdb",
                "--appendonly", "no", "--loglevel", "warning").redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(directory.resolve("redis.log").toFile())).start();
        jedis = new JedisPooled("127.0.0.1", port);
        awaitAssert(() -> {
            assertThat(server.isAlive()).isTrue();
            assertThat(jedis.ping()).isEqualTo("PONG");
        });
    }

    @AfterEach
    void stopServer() throws Exception {
        if (jedis != null) {
            jedis.close();
            jedis = null;
        }
        if (server != null && server.isAlive()) {
            try (var admin = new Jedis("127.0.0.1", port)) {
                admin.shutdown();
            } catch (JedisConnectionException expectedOnShutdown) {
                // Redis can close its socket before the shutdown reply.
            }
            if (!server.waitFor(5, TimeUnit.SECONDS)) {
                server.destroyForcibly();
                assertThat(server.waitFor(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    private ApplicationContextRunner contextRunner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(HostedRuntimeAutoConfiguration.class,
                        A2AAutoConfiguration.class, ConcurrencyAutoConfiguration.class,
                        AgentCoreExtAutoConfiguration.class, TrajectoryLinkAutoConfiguration.class))
                .withUserConfiguration(HostedExtAssemblyTest.Handlers.class)
                .withBean(RuntimeRedisClient.class, () -> new JedisPooledRuntimeRedisClient(jedis))
                .withPropertyValues("spring.application.name=hosted-trajectory-test",
                        "openjiuwen.service.trajectory.link.enabled=true");
    }

    @Test
    void sameIdentifiersStayLocalAcrossRedisRestartAndCleanup() throws Exception {
        try (var core = mockStatic(Runner.class)) {
            contextRunner().run(this::writeInterruptedRuns);
            stopServer();
            startServer();
            contextRunner().run(this::resumeRunsAndCheckCleanup);
        }
    }

    private void writeInterruptedRuns(AssertableApplicationContext context) throws Exception {
        assertThat(context).hasNotFailed();
        var lifecycle = context.getBean(HostedLifecycleCoordinator.class);
        lifecycle.runInitPhase();
        var catalog = context.getBean(HostedRuntimeCatalog.class);
        var a = catalog.resolve("a");
        var b = catalog.resolve("b");
        open(a, "only-a");
        open(b, "only-b");
        shadow(a, "only-a");
        shadow(b, "only-b");
        // Close in reverse order through the shared asynchronous writer.
        close(b, TaskState.TASK_STATE_INPUT_REQUIRED);
        close(a, TaskState.TASK_STATE_INPUT_REQUIRED);
        awaitSnapshots(a, b, 1);
        var mvc = MockMvcBuilders.standaloneSetup(context.getBean(TrajectoryQueryController.class)).build();
        assertQueries(mvc, "a", "only-a", "only-b", 1);
        assertQueries(mvc, "b", "only-b", "only-a", 1);
        var defaultAudit = mvc.perform(get("/manage/trajectory/audit").param("tenantId", TENANT)
                .param("conversationId", CONVERSATION)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(defaultAudit).contains("only-a").doesNotContain("only-b");
        mvc.perform(get("/manage/trajectory/audit").param("tenantId", "other-tenant")
                .param("conversationId", CONVERSATION).param("agentId", "b"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/manage/trajectory/runs").param("traceId", TRACE)
                .param("agentId", "missing")).andExpect(status().isNotFound());
        assertThat(context.getBeansOfType(AsyncTrajectoryWriter.class)).hasSize(1);
        assertWriter(context.getBean(AsyncTrajectoryWriter.class));
        // Save before Spring closes the borrowed connection pool.
        try (var admin = new Jedis("127.0.0.1", port)) {
            assertThat(admin.save()).isEqualTo("OK");
        }
        lifecycle.runShutdownPhase();
    }

    private void resumeRunsAndCheckCleanup(AssertableApplicationContext context) throws Exception {
        assertThat(context).hasNotFailed();
        var lifecycle = context.getBean(HostedLifecycleCoordinator.class);
        lifecycle.runInitPhase();
        var catalog = context.getBean(HostedRuntimeCatalog.class);
        var a = catalog.resolve("a");
        var b = catalog.resolve("b");
        var mvc = MockMvcBuilders.standaloneSetup(context.getBean(TrajectoryQueryController.class)).build();
        assertQueries(mvc, "a", "only-a", "only-b", 1);
        assertQueries(mvc, "b", "only-b", "only-a", 1);
        // Fresh decorators recover the interrupted run's seq from Redis.
        open(b, "only-b");
        open(a, "only-a");
        close(a, TaskState.TASK_STATE_COMPLETED);
        close(b, TaskState.TASK_STATE_FAILED);
        awaitSnapshots(a, b, 2);
        assertQueries(mvc, "a", "only-a", "only-b", 2);
        assertQueries(mvc, "b", "only-b", "only-a", 2);
        assertThat(store(a).getRecord(RedisTrajectoryStore.runKey(TASK + "#2")).orElseThrow())
                .contains("TASK_STATE_COMPLETED").doesNotContain("TASK_STATE_FAILED");
        assertThat(store(b).getRecord(RedisTrajectoryStore.runKey(TASK + "#2")).orElseThrow())
                .contains("TASK_STATE_FAILED").doesNotContain("TASK_STATE_COMPLETED");
        a.taskStore().delete(TASK);
        a.extension(TraceContextCarrier.class).orElseThrow().remove(CONVERSATION);
        // Exercise scan/delete's scoped round trip, not a claim that REST reset erases audit history.
        store(a).delete(store(a).scan("*").toArray(String[]::new));
        assertThat(store(a).scan("*")).isEmpty();
        assertThat(a.taskStore().get(TASK)).isNull();
        assertThat(b.taskStore().get(TASK)).isNotNull();
        assertThat(b.extension(TraceContextCarrier.class).orElseThrow().find(CONVERSATION)).isPresent();
        assertQueries(mvc, "b", "only-b", "only-a", 2);
        assertWriter(context.getBean(AsyncTrajectoryWriter.class));
        lifecycle.runShutdownPhase();
    }

    private static void open(HostedAgentRuntime target, String marker) {
        target.extension(TraceContextCarrier.class).orElseThrow().put(CONVERSATION,
                new TraceContextCarrier.Entry(TRACE, false, "a2a", TENANT, Instant.now()));
        target.taskStore().save(task(TaskState.TASK_STATE_WORKING), true);
        target.extension(AuditEventCollector.class).orElseThrow()
                .recordDecision(TENANT, CONVERSATION, "test-marker", Map.of("marker", marker));
    }

    private static void close(HostedAgentRuntime target, TaskState state) {
        target.taskStore().save(task(state), false);
    }

    private static void shadow(HostedAgentRuntime target, String marker) {
        target.taskStore().save(Task.builder().id("shadow:same-parent").contextId(CONVERSATION)
                .status(new TaskStatus(TaskState.TASK_STATE_INPUT_REQUIRED))
                .metadata(Map.of("_remote_batch", Map.of("parentTaskId", TASK, "members", List.of(Map.of(
                        "remoteTaskId", "same-remote-task", "toolCallId", "same-tool-call",
                        "agentName", marker, "state", "INPUT_REQUIRED")))))
                .build(), true);
    }

    private static Task task(TaskState state) {
        return Task.builder().id(TASK).contextId(CONVERSATION).status(new TaskStatus(state)).build();
    }

    private static RedisTrajectoryStore store(HostedAgentRuntime target) {
        return target.extension(RedisTrajectoryStore.class).orElseThrow();
    }

    private static void awaitSnapshots(HostedAgentRuntime a, HostedAgentRuntime b, int rounds)
            throws InterruptedException {
        awaitAssert(() -> {
            for (var target : new HostedAgentRuntime[] {a, b}) {
                assertThat(target.extension(AuditSnapshotStore.class).orElseThrow().replay(TENANT, CONVERSATION))
                        .hasSize(rounds).allMatch(entry -> !entry.isGap());
                assertThat(store(target).scanRoundKeys(TASK)).hasSize(rounds);
            }
        });
    }

    private static void assertQueries(MockMvc mvc, String id, String own, String other, int rounds) throws Exception {
        var audit = mvc.perform(get("/manage/trajectory/audit").param("tenantId", TENANT)
                .param("conversationId", CONVERSATION).param("agentId", id)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(audit).contains(own).doesNotContain(other);
        var runs = mvc.perform(get("/manage/trajectory/runs").param("traceId", TRACE)
                .param("tenantId", TENANT).param("agentId", id)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(runs).contains(TASK + "#" + rounds, "same-remote-task", own).doesNotContain(other);
    }

    private static void assertWriter(AsyncTrajectoryWriter writer) {
        assertThat(writer.getFailedCount()).isZero();
        assertThat(writer.getDroppedCount()).isZero();
    }

    private static void awaitAssert(Runnable assertion) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (true) {
            try {
                assertion.run();
                return;
            } catch (AssertionError | JedisConnectionException pending) {
                if (System.nanoTime() >= deadline) {
                    throw pending;
                }
                Thread.sleep(25);
            }
        }
    }
}
