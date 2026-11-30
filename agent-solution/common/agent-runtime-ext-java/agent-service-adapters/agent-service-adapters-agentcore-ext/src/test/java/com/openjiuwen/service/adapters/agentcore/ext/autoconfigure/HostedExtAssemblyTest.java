/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.service.adapters.agentcore.agentfw.CoreRunnerLifecycleCoordinator;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentFactory;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentInstanceManager;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.HttpContextBridge;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.OtelAutoConfiguration;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.egress.EgressContextStash;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.http.HttpRequestSpanFilter;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubManager;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.TrajectoryLinkAutoConfiguration;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.identity.TraceContextCarrier;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.identity.TraceIdentityFilter;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.store.AsyncTrajectoryWriter;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.store.RedisTrajectoryStore;
import com.openjiuwen.service.app.autoconfigure.A2AAutoConfiguration;
import com.openjiuwen.service.app.autoconfigure.HostedRuntimeAutoConfiguration;
import com.openjiuwen.service.app.config.DefaultAgentServiceIdentity;
import com.openjiuwen.service.app.hosting.HostedIngressResolver;
import com.openjiuwen.service.app.hosting.HostedLifecycleCoordinator;
import com.openjiuwen.service.app.hosting.HostedRuntimeCatalog;
import com.openjiuwen.service.app.lifecycle.ActiveStreamInterruptor;
import com.openjiuwen.service.app.lifecycle.AgentLifecycleHooks;
import com.openjiuwen.service.app.lifecycle.DefaultAgentReadiness;
import com.openjiuwen.service.spec.concurrency.ActiveTaskQuery;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionGate;
import com.openjiuwen.service.spec.concurrency.TaskAdmissionListener;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.hosting.ScopedRuntimeRedisClient;
import com.openjiuwen.service.spec.lifecycle.AgentServiceIdentity;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;

import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import jakarta.servlet.http.HttpServletRequest;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Verifies hosted handlers share process resources while keeping instance dependencies separate.
 *
 * @since 2026-09-10
 */
class HostedExtAssemblyTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(HostedRuntimeAutoConfiguration.class, A2AAutoConfiguration.class,
                    ConcurrencyAutoConfiguration.class, AgentCoreExtAutoConfiguration.class))
            .withUserConfiguration(Handlers.class)
            .withPropertyValues("spring.application.name=hosted-ext-test",
                    "openjiuwen.service.concurrency.max-concurrent-tasks=4");

    @Test
    void preservesPlainHandlerAndInjectedExtSubclassIdentity() {
        try (var core = mockStatic(Runner.class)) {
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(HostedRuntimeAutoConfiguration.class,
                            A2AAutoConfiguration.class, ConcurrencyAutoConfiguration.class,
                            AgentCoreExtAutoConfiguration.class))
                    .withUserConfiguration(MixedHandlers.class)
                    .withBean(BusinessDependency.class, BusinessDependency::new)
                    .withPropertyValues("spring.application.name=mixed-hosting")
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        var lifecycle = context.getBean(HostedLifecycleCoordinator.class);
                        lifecycle.runInitPhase();
                        var catalog = context.getBean(HostedRuntimeCatalog.class);
                        var request = new ServeRequest();
                        request.setConversationId("unchanged-context");
                        var injected = context.getBean("first", InjectedExtHandler.class);
                        assertThat(catalog.resolve("a").handler()).isSameAs(injected);
                        assertThat(injected.dependency).isSameAs(context.getBean(BusinessDependency.class));
                        assertThat(catalog.resolve("a").handler().query(request).getResult())
                                .isEqualTo(Map.of("content", "injected-subclass"));
                        assertThat(catalog.resolve("plain").handler().query(request).getResult())
                                .isEqualTo(Map.of("content", "plain-handler"));
                        assertThat(catalog.resolve("plain").taskStore()).isNotSameAs(catalog.resolve("a").taskStore());
                        lifecycle.runShutdownPhase();
                        core.verify(Runner::start, times(1));
                        core.verify(Runner::stop, times(1));
                    });
        }
    }

    @Test
    void skillHubShutdownKeepsCleaningAndPreservesFailureChain() {
        var managers = List.of(mock(SkillHubManager.class), mock(SkillHubManager.class), mock(SkillHubManager.class));
        var definitions = HostedAgentDefinitions.builder();
        for (int index = 0; index < managers.size(); index++) {
            var handler = mock(JiuwenCoreAgentExtHandler.class);
            when(handler.hostedSkillHubManager()).thenReturn(managers.get(index));
            definitions.add("agent-" + index, handler);
        }
        var lifecycle = new AgentCoreExtAutoConfiguration().hostedExtLifecycle();
        lifecycle.prepare("shutdown-test", definitions.build());
        lifecycle.start();
        var firstFailure = new IllegalArgumentException("first stop failed");
        var nextFailure = new UnsupportedOperationException("next stop failed");
        doThrow(firstFailure).when(managers.get(2)).stop();
        doThrow(nextFailure).when(managers.get(1)).stop();

        var failure = assertThrows(IllegalStateException.class, lifecycle::stop);
        assertThat(failure).hasMessage("Failed to stop hosted SkillHub managers").hasCauseReference(firstFailure);
        assertThat(firstFailure.getSuppressed()).containsExactly(nextFailure);
        // The failed shutdown still clears ownership; a repeated stop must not close managers again.
        lifecycle.stop();
        var order = inOrder(managers.get(2), managers.get(1), managers.get(0));
        order.verify(managers.get(2)).stop();
        order.verify(managers.get(1)).stop();
        order.verify(managers.get(0)).stop();
        order.verifyNoMoreInteractions();
    }

    static final class BusinessDependency {
        String response() {
            return "injected-subclass";
        }
    }

    static final class InjectedExtHandler extends JiuwenCoreAgentExtHandler {
        @Autowired
        private BusinessDependency dependency;

        InjectedExtHandler() {
            super(new Object());
        }

        @Override
        public QueryResponse query(ServeRequest request) {
            return new QueryResponse(Map.of("content", dependency.response()), request.getConversationId());
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class MixedHandlers extends Handlers {
        @Override
        @Bean(destroyMethod = "")
        JiuwenCoreAgentExtHandler first() {
            return new InjectedExtHandler();
        }

        @Override
        @Bean
        HostedAgentDefinitions definitions(@Qualifier("first") AgentHandler first,
                @Qualifier("second") AgentHandler second) {
            AgentHandler plain = new AgentHandler() {
                @Override
                public QueryResponse query(ServeRequest request) {
                    return new QueryResponse(Map.of("content", "plain-handler"), request.getConversationId());
                }

                @Override
                public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
                    observer.onComplete();
                }
            };
            return HostedAgentDefinitions.builder().add("a", first).add("b", second).add("plain", plain).build();
        }
    }

    @Test
    void hostedShutdownClosesWriterBeforeBeanDestruction() {
        RuntimeRedisClient redis = mock(RuntimeRedisClient.class);
        when(redis.scanIter(anyString())).thenReturn(List.of());
        try (var core = mockStatic(Runner.class)) {
            runner.withConfiguration(AutoConfigurations.of(TrajectoryLinkAutoConfiguration.class))
                    .withBean(RuntimeRedisClient.class, () -> redis)
                    .withPropertyValues("openjiuwen.service.trajectory.link.enabled=true",
                            "openjiuwen.service.lifecycle.shutdown-timeout-ms=0")
                    .run(context -> {
                        var lifecycle = context.getBean(HostedLifecycleCoordinator.class);
                        lifecycle.runInitPhase();
                        var writer = context.getBean(AsyncTrajectoryWriter.class);
                        var entered = new CountDownLatch(1);
                        var release = new CountDownLatch(1);
                        var exited = new CountDownLatch(1);
                        var interruption = new AtomicReference<InterruptedException>();
                        writer.submit(() -> {
                            entered.countDown();
                            try {
                                release.await();
                            } catch (InterruptedException failure) {
                                // Report an unexpected interruption to the test thread.
                                interruption.set(failure);
                            } finally {
                                exited.countDown();
                            }
                        });
                        try {
                            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
                            long started = System.nanoTime();
                            lifecycle.runShutdownPhase();
                            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(2000L);
                            assertThat(exited.getCount()).isEqualTo(1);
                            long dropped = writer.getDroppedCount();
                            writer.submit(() -> { });
                            assertThat(writer.getDroppedCount()).isEqualTo(dropped + 1);
                        } finally {
                            release.countDown();
                            assertThat(exited.await(2, TimeUnit.SECONDS)).isTrue();
                            assertThat(interruption.get()).as("in-flight write must not be interrupted").isNull();
                        }
                    });
        }
    }

    @Test
    void keepsSameTaskIdsLocalAndReadsGlobalAdmissionCountOnce() {
        try (var core = mockStatic(Runner.class)) {
            runner.run(context -> {
                assertThat(context).hasNotFailed();
                var lifecycle = context.getBean(HostedLifecycleCoordinator.class);
                lifecycle.runInitPhase();
                var catalog = context.getBean(HostedRuntimeCatalog.class);
                var first = catalog.resolve("a").extension(TaskAdmissionListener.class).orElseThrow();
                var second = catalog.resolve("b").extension(TaskAdmissionListener.class).orElseThrow();
                var gate = context.getBean(TaskAdmissionGate.class);
                var query = context.getBean(ActiveTaskQuery.class);
                assertThat(query.snapshot("unknown")).isEmpty();
                assertThat(query.snapshot("a").orElseThrow().getCurrentActiveTasks()).isZero();
                assertThat(first).isNotSameAs(second);
                assertThat(gate.tryAcquire()).isTrue();
                assertThat(gate.tryAcquire()).isTrue();
                first.onAdmitted("same-task", "same-conversation");
                second.onAdmitted("same-task", "same-conversation");
                assertThat(query.snapshot().getTasks()).hasSize(2);
                assertThat(query.snapshot().getCurrentActiveTasks()).isEqualTo(2);
                var firstSnapshot = query.snapshot("a").orElseThrow();
                assertThat(firstSnapshot.getMaxConcurrentTasks()).isEqualTo(4);
                assertThat(firstSnapshot.getCurrentActiveTasks()).isEqualTo(1);
                assertThat(firstSnapshot.getTasks()).extracting(task -> task.getTaskId()).containsExactly("same-task");
                assertThat(query.snapshot("b").orElseThrow().getCurrentActiveTasks()).isEqualTo(1);
                first.onReleased("same-task", "same-conversation");
                gate.release();
                assertThat(query.snapshot().getTasks()).hasSize(1);
                assertThat(query.snapshot().getCurrentActiveTasks()).isEqualTo(1);
                assertThat(query.snapshot("a").orElseThrow().getTasks()).isEmpty();
                assertThat(query.snapshot("a").orElseThrow().getCurrentActiveTasks()).isZero();
                assertThat(query.snapshot("b").orElseThrow().getTasks()).hasSize(1);
                second.onReleased("same-task", "same-conversation");
                gate.release();
                lifecycle.runShutdownPhase();
                assertThat(query.snapshot().getTasks()).isEmpty();
                assertThat(query.snapshot("a")).isEmpty();
                assertThat(query.snapshot("b")).isEmpty();
                verify(context.getBean(SkillHubManager.class), times(1)).start();
                verify(context.getBean(SkillHubManager.class), times(1)).stop();
                core.verify(Runner::start, times(1));
                core.verify(Runner::stop, times(1));
            });
        }
    }

    @Test
    void hostedHttpSpanAndCleanupOnlyTouchSelectedBridge() {
        try (var core = mockStatic(Runner.class); var provider = SdkTracerProvider.builder().build()) {
            runner.withConfiguration(AutoConfigurations.of(OtelAutoConfiguration.class))
                    .withPropertyValues("openjiuwen.service.otel.enabled=true")
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        var lifecycle = context.getBean(HostedLifecycleCoordinator.class);
                        lifecycle.runInitPhase();
                        var catalog = context.getBean(HostedRuntimeCatalog.class);
                        var first = catalog.resolve("a");
                        var second = catalog.resolve("b");
                        var firstBridge = first.extension(HttpContextBridge.class).orElseThrow();
                        var secondBridge = second.extension(HttpContextBridge.class).orElseThrow();
                        var firstStash = first.extension(EgressContextStash.Local.class).orElseThrow();
                        var secondStash = second.extension(EgressContextStash.Local.class).orElseThrow();
                        var existing = provider.get("test").spanBuilder("existing").startSpan();
                        firstBridge.put("same", new HttpContextBridge.Entry(existing));
                        firstStash.put("same", existing.storeInContext(Context.root()));
                        var filter = new HttpRequestSpanFilter(provider.get("test"), firstBridge, true, firstStash);
                        var request = new MockHttpServletRequest("POST", "/v1/query");
                        request.setContent("{\"agent_id\":\"b\",\"conversation_id\":\"same\"}"
                                .getBytes(StandardCharsets.UTF_8));
                        filter.doFilter(request, new MockHttpServletResponse(), (req, response) -> {
                            assertThat(secondBridge.get("same")).isNull();
                            HostedIngressResolver.selected(assertInstanceOf(HttpServletRequest.class, req), second);
                            assertThat(secondBridge.get("same")).isNotNull();
                            assertThat(firstBridge.get("same").getSpan()).isSameAs(existing);
                            secondStash.put("same", Context.root());
                        });
                        assertThat(secondBridge.get("same")).isNull();
                        assertThat(secondStash.find("same")).isEmpty();
                        assertThat(firstBridge.get("same").getSpan()).isSameAs(existing);
                        assertThat(firstStash.find("same")).isPresent();
                        existing.end();
                        lifecycle.runShutdownPhase();
                    });
        }
    }

    @Test
    void trajectoryStateIsChosenAfterRoutingAndRedisKeysAreScoped() {
        RuntimeRedisClient redis = mock(RuntimeRedisClient.class);
        when(redis.scanIter(anyString())).thenReturn(List.of());
        try (var core = mockStatic(Runner.class)) {
            runner.withConfiguration(AutoConfigurations.of(TrajectoryLinkAutoConfiguration.class))
                    .withBean(RuntimeRedisClient.class, () -> redis)
                    .withPropertyValues("openjiuwen.service.trajectory.link.enabled=true")
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        var lifecycle = context.getBean(HostedLifecycleCoordinator.class);
                        lifecycle.runInitPhase();
                        var catalog = context.getBean(HostedRuntimeCatalog.class);
                        var first = catalog.resolve("a");
                        var second = catalog.resolve("b");
                        var defaultCarrier = context.getBean(TraceContextCarrier.class);
                        var carrier = second.extension(TraceContextCarrier.class).orElseThrow();
                        assertThat(carrier).isNotSameAs(defaultCarrier);
                        assertThat(first.extension(TraceContextCarrier.class)).contains(defaultCarrier);
                        var filter = new TraceIdentityFilter(defaultCarrier, first.taskStore(),
                                first.extension(RedisTrajectoryStore.class).orElseThrow(), true);
                        var request = new MockHttpServletRequest("POST", "/v1/query");
                        request.setContent("{\"agent_id\":\"b\",\"conversation_id\":\"same\"}"
                                .getBytes(StandardCharsets.UTF_8));
                        request.addHeader("traceparent", "00-11111111111111111111111111111111-2222222222222222-01");
                        filter.doFilter(request, new MockHttpServletResponse(), (req, response) -> {
                            assertThat(carrier.find("same")).isEmpty();
                            assertThat(defaultCarrier.find("same")).isEmpty();
                            HostedIngressResolver.selected(assertInstanceOf(HttpServletRequest.class, req), second);
                            assertThat(carrier.find("same").orElseThrow().getTraceId())
                                    .isEqualTo("11111111111111111111111111111111");
                            assertThat(defaultCarrier.find("same")).isEmpty();
                        });
                        String key = RedisTrajectoryStore.runKey("shared-task#1");
                        first.extension(RedisTrajectoryStore.class).orElseThrow().getRecord(key);
                        second.extension(RedisTrajectoryStore.class).orElseThrow().getRecord(key);
                        verify(redis).get(ScopedRuntimeRedisClient.namespace("hosted-ext-test", "a") + key);
                        verify(redis).get(ScopedRuntimeRedisClient.namespace("hosted-ext-test", "b") + key);
                        lifecycle.runShutdownPhase();
                    });
        }
    }

    @Test
    void doesNotInjectGlobalTaskFactoryIntoHostedHandlers() {
        runner.withBean(AgentFactory.class, () -> mock(AgentFactory.class)).run(context -> {
            assertThat(context).hasNotFailed().doesNotHaveBean(AgentInstanceManager.class);
            assertThat(context.getBean("first", JiuwenCoreAgentExtHandler.class).hostedAgentManager()).isNull();
            assertThat(context.getBean("second", JiuwenCoreAgentExtHandler.class).hostedAgentManager()).isNull();
        });
    }

    @Test
    void rejectsExplicitlySharedTaskManagerBeforePublishing() {
        runner.run(context -> {
            var manager = new AgentInstanceManager(mock(AgentFactory.class));
            context.getBean("first", JiuwenCoreAgentExtHandler.class).setAgentManager(manager);
            context.getBean("second", JiuwenCoreAgentExtHandler.class).setAgentManager(manager);
            assertThatThrownBy(context.getBean(HostedLifecycleCoordinator.class)::runInitPhase)
                    .hasStackTraceContaining("must not share an AgentInstanceManager");
            assertThatThrownBy(context.getBean(HostedRuntimeCatalog.class)::instances)
                    .hasMessageContaining("not ready");
        });
    }

    @Configuration(proxyBeanMethods = false)
    static class Handlers {
        @Bean(destroyMethod = "")
        JiuwenCoreAgentExtHandler first() {
            return new JiuwenCoreAgentExtHandler(new Object());
        }

        @Bean(destroyMethod = "")
        JiuwenCoreAgentExtHandler second() {
            return new JiuwenCoreAgentExtHandler(new Object());
        }

        @Bean
        HostedAgentDefinitions definitions(@Qualifier("first") AgentHandler first,
                @Qualifier("second") AgentHandler second) {
            return HostedAgentDefinitions.builder().add("a", first).add("b", second).build();
        }

        @Bean
        CoreRunnerLifecycleCoordinator coreLifecycle() {
            return new CoreRunnerLifecycleCoordinator(null, null);
        }

        @Bean
        SkillHubManager skillHubManager() {
            return mock(SkillHubManager.class);
        }

        @Bean
        AgentServiceIdentity identity(Environment environment) {
            return new DefaultAgentServiceIdentity(environment);
        }

        @Bean
        DefaultAgentReadiness readiness() {
            return new DefaultAgentReadiness();
        }

        @Bean
        AgentLifecycleHooks hooks() {
            return new AgentLifecycleHooks(List.of(), List.of(), List.of());
        }

        @Bean
        ActiveStreamInterruptor interruptor(ObjectProvider<ServeOrchestrator> orchestrator) {
            return new ActiveStreamInterruptor(orchestrator, List.of());
        }
    }
}
