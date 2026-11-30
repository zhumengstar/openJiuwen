package com.openjiuwen.swarm.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.swarm.common.extensions.BaseExtension;
import com.openjiuwen.swarm.common.extensions.DefaultExtensionManager;
import com.openjiuwen.swarm.common.extensions.DefaultExtensionRegistry;
import com.openjiuwen.swarm.common.extensions.ExtensionConfig;
import com.openjiuwen.swarm.common.extensions.ExtensionMetadata;
import com.openjiuwen.swarm.common.extensions.GatewayHookEvents;
import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;
import com.openjiuwen.swarm.gateway.channel_manager.web.WebChannel;
import com.openjiuwen.swarm.gateway.channel_manager.web.WebChannelConfig;
import com.openjiuwen.swarm.gateway.channel_manager.RobotMessageRouter;
import com.openjiuwen.swarm.gateway.message_handler.MessageHandler;
import com.openjiuwen.swarm.gateway.cron.CronSchedulerService;
import com.openjiuwen.swarm.gateway.routing.AgentServerClient;
import com.openjiuwen.swarm.gateway.runtime.GatewayRuntime;
import com.openjiuwen.swarm.gateway.runtime.GatewayRuntimeAware;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Stream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class AppGatewayExtensionLifecycleTest {
    @Test
    void ownsLoadHooksAndReverseShutdownAsOneLifecycle() {
        List<String> events = new ArrayList<>();
        DefaultExtensionRegistry registry = new DefaultExtensionRegistry(new ExtensionConfig(
                Map.of(), LoggerFactory.getLogger(getClass())));
        BaseExtension extension = new BaseExtension() {
            @Override
            public ExtensionMetadata getMetadata() {
                return new ExtensionMetadata("test", "test", "1.0.0", "", "test", "0.2.5",
                        Map.of(), null);
            }

            @Override
            public CompletableFuture<Void> initialize(ExtensionConfig config) {
                events.add("initialize");
                registry.registerHook(GatewayHookEvents.GATEWAY_STARTED,
                        context -> completed(events, "gateway-started"), 0);
                registry.registerHook(GatewayHookEvents.GATEWAY_STOPPED,
                        context -> completed(events, "gateway-stopped"), 0);
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public CompletableFuture<Void> shutdown() {
                events.add("shutdown");
                return CompletableFuture.completedFuture(null);
            }
        };
        DefaultExtensionManager manager = new DefaultExtensionManager(registry, getClass().getClassLoader(),
                List.of(ignored -> List.of(extension)));
        AppGateway gateway = new AppGateway("ws://127.0.0.1:18093", "127.0.0.1", 18999, "/ws",
                null, registry, manager);

        gateway.startExtensionRuntime();
        gateway.triggerGatewayStarted();
        gateway.shutdown();
        gateway.shutdown();

        assertThat(events).containsExactly("initialize", "gateway-started", "gateway-stopped", "shutdown");
        assertThat(registry.getExtensions()).isEmpty();
    }

    @Test
    void runsCompleteLifecycleWithInjectedClientAndRuntimeAwareExtension() throws Exception {
        List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        DefaultExtensionRegistry registry = new DefaultExtensionRegistry(new ExtensionConfig(
                Map.of(), LoggerFactory.getLogger(getClass())));
        RuntimeExtension extension = new RuntimeExtension(registry, events);
        DefaultExtensionManager manager = new DefaultExtensionManager(registry, getClass().getClassLoader(),
                List.of(ignored -> List.of(extension)));
        FakeAgentClient client = new FakeAgentClient(events);
        TestAppGateway gateway = new TestAppGateway(client, registry, manager);

        CompletableFuture<Void> run = CompletableFuture.runAsync(() -> {
            try {
                gateway.run();
            } catch (Exception error) {
                throw new RuntimeException(error);
            }
        });
        try {
            Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                    .until(() -> events.contains("gateway-started"));
            assertThat(gateway.webChannels).isOne();
            assertThat(gateway.gatewayServers).isOne();
            assertThat(extension.runtime).isNotNull();
            assertThat(((CronSchedulerService) getField(gateway, "cronScheduler")).isRunning()).isTrue();
        } finally {
            gateway.shutdown();
            resetMessageHandlerSingleton();
        }
        run.get(5, TimeUnit.SECONDS);

        assertThat(events).containsSubsequence("initialize", "client-connect", "bind", "gateway-started",
                "gateway-stopped", "unbind", "client-disconnect", "shutdown");
        assertThat(getField(gateway, "cronScheduler")).isNull();
        assertThat(registry.getExtensions()).isEmpty();
    }

    private static CompletableFuture<Void> completed(List<String> events, String event) {
        events.add(event);
        return CompletableFuture.completedFuture(null);
    }

    private static void resetMessageHandlerSingleton() throws Exception {
        java.lang.reflect.Field field = MessageHandler.class.getDeclaredField("instance");
        field.setAccessible(true);
        field.set(null, null);
    }

    private static Object getField(Object target, String name) throws Exception {
        java.lang.reflect.Field field = AppGateway.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static final class RuntimeExtension implements BaseExtension, GatewayRuntimeAware {
        private final DefaultExtensionRegistry registry;
        private final List<String> events;
        private volatile GatewayRuntime runtime;

        private RuntimeExtension(DefaultExtensionRegistry registry, List<String> events) {
            this.registry = registry;
            this.events = events;
        }

        @Override public ExtensionMetadata getMetadata() {
            return new ExtensionMetadata("runtime", "runtime", "1.0.0", "", "test", "0.2.5", Map.of(), null);
        }
        @Override public CompletableFuture<Void> initialize(ExtensionConfig config) {
            events.add("initialize");
            registry.registerHook(GatewayHookEvents.GATEWAY_STARTED,
                    ignored -> completed(events, "gateway-started"), 0);
            registry.registerHook(GatewayHookEvents.GATEWAY_STOPPED,
                    ignored -> completed(events, "gateway-stopped"), 0);
            return CompletableFuture.completedFuture(null);
        }
        @Override public CompletableFuture<Void> bindGatewayRuntime(GatewayRuntime runtime) {
            this.runtime = runtime;
            events.add("bind");
            return CompletableFuture.completedFuture(null);
        }
        @Override public CompletableFuture<Void> unbindGatewayRuntime() {
            events.add("unbind");
            runtime = null;
            return CompletableFuture.completedFuture(null);
        }
        @Override public CompletableFuture<Void> shutdown() {
            events.add("shutdown");
            return CompletableFuture.completedFuture(null);
        }
    }

    private static final class FakeAgentClient implements AgentServerClient {
        private final List<String> events;
        private FakeAgentClient(List<String> events) { this.events = events; }
        @Override public CompletableFuture<Void> connect(String uri) {
            events.add("client-connect");
            return CompletableFuture.completedFuture(null);
        }
        @Override public CompletableFuture<Void> disconnect() {
            events.add("client-disconnect");
            return CompletableFuture.completedFuture(null);
        }
        @Override public void setOrUpdateServerConfig(Map<String, Object> config, Map<String, String> env) { }
        @Override public CompletableFuture<AgentResponse> sendRequest(E2AEnvelope envelope) {
            return CompletableFuture.completedFuture(new AgentResponse(envelope.getRequestId(), envelope.getChannel()));
        }
        @Override public Stream<AgentResponseChunk> sendRequestStream(E2AEnvelope envelope) {
            return Stream.empty();
        }
        @Override public void setServerPushHandler(
                Function<Map<String, Object>, CompletableFuture<Void>> handler) { }
    }

    private static final class TestAppGateway extends AppGateway {
        private int webChannels;
        private int gatewayServers;

        private TestAppGateway(AgentServerClient client, DefaultExtensionRegistry registry,
                DefaultExtensionManager manager) {
            super("ws://agent.example", "127.0.0.1", 0, "/ws", client, registry, manager);
        }

        @Override void prepareWorkspace() {
            // Lifecycle tests do not write to the developer's real workspace.
        }

        @Override WebChannel createWebChannel(WebChannelConfig config, RobotMessageRouter router) {
            webChannels++;
            return new WebChannel(config, router) {
                @Override public CompletableFuture<Void> start() { return CompletableFuture.completedFuture(null); }
                @Override public CompletableFuture<Void> stop() { return CompletableFuture.completedFuture(null); }
            };
        }

        @Override GatewayServer createGatewayServer(GatewayServerConfig config, RobotMessageRouter router) {
            gatewayServers++;
            return new GatewayServer(config, router) {
                @Override public CompletableFuture<Void> start() { return CompletableFuture.completedFuture(null); }
                @Override public CompletableFuture<Void> stop() { return CompletableFuture.completedFuture(null); }
            };
        }
    }
}
