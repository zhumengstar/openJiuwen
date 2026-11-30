/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.gateway;

import static org.junit.jupiter.api.Assertions.*;

import java.util.LinkedHashMap;
import java.util.Map;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.common.extensions.DefaultExtensionRegistry;
import com.openjiuwen.swarm.common.extensions.DefaultExtensionManager;
import com.openjiuwen.swarm.common.extensions.ExtensionConfig;
import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.ReqMethod;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;
import com.openjiuwen.swarm.gateway.channel_manager.ChannelManager;
import com.openjiuwen.swarm.gateway.channel_manager.BaseChannel;
import com.openjiuwen.swarm.gateway.channel_manager.RobotMessageRouter;
import com.openjiuwen.swarm.gateway.channel_manager.web.WebChannelConfig;
import com.openjiuwen.swarm.gateway.routing.AgentServerClient;
import org.slf4j.LoggerFactory;


/**
 * 单元测试：{@link AppGateway} 的静态方法。
 *
 * <p>对齐 Python {@code app_gateway.py} 中 {@code normalize_gateway_message} 的行为预期。
 *
 * @since 0.2.0
 */
class AppGatewayTest {

    @TempDir
    Path temporaryDirectory;

    // ── forward lists ──────────────────────────────────

    @Test
    void webForwardAndAckCoversRpcsWithServerSideHandlers() throws Exception {
        // session.switch and session.kvc.prepare drive the AgentServer KVC
        // foreground/offload lifecycle; dropping them from the forward list
        // silently disables offload for every WebUI session switch.
        Field forwardAndAck = AppGateway.class.getDeclaredField("WEB_FORWARD_AND_ACK");
        forwardAndAck.setAccessible(true);
        @SuppressWarnings("unchecked")
        java.util.Set<String> methods = (java.util.Set<String>) forwardAndAck.get(null);
        assertTrue(methods.containsAll(java.util.Set.of(
                        "chat.send", "chat.interrupt", "history.get",
                        "session.kvc.prepare", "session.switch")),
                () -> "WEB_FORWARD_AND_ACK missing server-handled RPCs: " + methods);
    }

    // ── normalizeGatewayMessage ────────────────────────

    @Test
    void normalize_contentWithoutQuery_setsQueryFromContent() {
        Message msg = new Message();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("content", "hello world");
        msg.setParams(params);
        Message result = AppGateway.normalizeGatewayMessage(msg);
        assertEquals("hello world", result.getParams().get("query"));
        assertEquals("hello world", result.getParams().get("content"));
    }

    @Test
    void normalize_queryAlreadyPresent_doesNotOverwrite() {
        Message msg = new Message();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("content", "from content");
        params.put("query", "original query");
        msg.setParams(params);
        Message result = AppGateway.normalizeGatewayMessage(msg);
        assertEquals("original query", result.getParams().get("query"));
    }

    @Test
    void normalize_emptyContent_doesNotSetQuery() {
        Message msg = new Message();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("content", "");
        msg.setParams(params);
        Message result = AppGateway.normalizeGatewayMessage(msg);
        assertFalse(result.getParams().containsKey("query"));
    }

    @Test
    void normalize_nullParams_returnsMessageUnchanged() {
        Message msg = new Message();
        msg.setParams(null);
        Message result = AppGateway.normalizeGatewayMessage(msg);
        assertNull(result.getParams());
    }

    @Test
    void normalize_chatResume_coercedToChatCancel() {
        Message msg = new Message();
        msg.setReqMethod(ReqMethod.CHAT_RESUME);
        Message result = AppGateway.normalizeGatewayMessage(msg);
        assertEquals(ReqMethod.CHAT_CANCEL, result.getReqMethod());
    }

    @Test
    void normalize_chatSend_notCoerced() {
        Message msg = new Message();
        msg.setParams(new LinkedHashMap<>());
        msg.setReqMethod(ReqMethod.CHAT_SEND);
        Message result = AppGateway.normalizeGatewayMessage(msg);
        assertEquals(ReqMethod.CHAT_SEND, result.getReqMethod());
        assertTrue(result.isStream());
        assertEquals(true, result.getParams().get("is_stream"));
    }

    @Test
    void normalize_historyGet_forcesStreaming() {
        Message msg = new Message();
        msg.setParams(new LinkedHashMap<>(Map.of("is_stream", false)));
        msg.setReqMethod(ReqMethod.HISTORY_GET);
        Message result = AppGateway.normalizeGatewayMessage(msg);
        assertTrue(result.isStream());
        assertEquals(true, result.getParams().get("is_stream"));
    }

    @Test
    void normalize_nullReqMethod_notCoerced() {
        Message msg = new Message();
        msg.setReqMethod(null);
        Message result = AppGateway.normalizeGatewayMessage(msg);
        assertNull(result.getReqMethod());
    }

    @Test
    void normalize_contentAndChatResume_bothApplied() {
        Message msg = new Message();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("content", "resume content");
        msg.setParams(params);
        msg.setReqMethod(ReqMethod.CHAT_RESUME);
        Message result = AppGateway.normalizeGatewayMessage(msg);
        assertEquals("resume content", result.getParams().get("query"));
        assertEquals(ReqMethod.CHAT_CANCEL, result.getReqMethod());
    }

    @Test
    void normalize_nonStringContent_doesNotSetQuery() {
        Message msg = new Message();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("content", 42);
        msg.setParams(params);
        Message result = AppGateway.normalizeGatewayMessage(msg);
        assertFalse(result.getParams().containsKey("query"));
    }

    @Test
    void appliesEnabledChannelConfigurationAndRemovesDisabledChannels() throws Exception {
        DefaultExtensionRegistry registry = new DefaultExtensionRegistry(new ExtensionConfig(
                Map.of(), LoggerFactory.getLogger(getClass())));
        AppGateway gateway = new AppGateway("ws://agent", "127.0.0.1", 0, "/ws",
                new NoopAgentClient(), registry);
        ChannelManager manager = new ChannelManager(null, Map.of());
        setField(gateway, "channelManager", manager);
        setField(gateway, "router", new RobotMessageRouter());

        gateway.applyChannelConfig("feishu", Map.of(
                "enabled", "true", "app_id", "id", "app_secret", "secret", "bot_name", "bot",
                "my_user_id", "me", "group_digital_avatar", true, "enable_memory", true,
                "enable_streaming", false));
        gateway.applyChannelConfig("wechat", Map.of(
                "enabled", true, "base_url", "", "bot_token", "token", "auto_login", false,
                "enable_streaming", false));
        gateway.applyChannelConfig("unknown", Map.of("enabled", true));

        assertNotNull(manager.getChannel("feishu"));
        assertNotNull(manager.getChannel("wechat"));
        Object firstWechat = manager.getChannel("wechat");
        gateway.applyChannelConfig("wechat", Map.of("enabled", true, "bot_token", "replacement"));
        assertNotSame(firstWechat, manager.getChannel("wechat"));
        gateway.applyChannelConfig("feishu", Map.of("enabled", false));
        gateway.applyChannelConfig("wechat", Map.of("enabled", false));
        assertNull(manager.getChannel("feishu"));
        assertNull(manager.getChannel("wechat"));
    }

    @Test
    void runtimeChannelReplacementStopsOldStartsNewAndRollsBackFailedStart() throws Exception {
        AppGateway gateway = new AppGateway("ws://agent", "127.0.0.1", 0, "/ws",
                new NoopAgentClient(), new DefaultExtensionRegistry(new ExtensionConfig(
                        Map.of(), LoggerFactory.getLogger(getClass()))));
        ChannelManager manager = new ChannelManager(null, Map.of());
        setField(gateway, "channelManager", manager);
        setField(gateway, "channelsStarted", true);
        TrackingChannel old = new TrackingChannel(false);
        TrackingChannel replacement = new TrackingChannel(false);
        manager.registerChannel("dynamic", old);

        gateway.replaceChannel("dynamic", replacement);

        assertEquals(1, old.stops.get());
        assertEquals(1, replacement.starts.get());
        assertSame(replacement, manager.getChannel("dynamic"));

        TrackingChannel failing = new TrackingChannel(true);
        assertThrows(RuntimeException.class, () -> gateway.replaceChannel("dynamic", failing));
        assertEquals(1, replacement.stops.get());
        assertNull(manager.getChannel("dynamic"));
    }

    @Test
    void validatesExtensionConstructorPairingAndAllowsRepeatedShutdown() {
        DefaultExtensionRegistry managedRegistry = new DefaultExtensionRegistry(new ExtensionConfig(
                Map.of(), LoggerFactory.getLogger(getClass())));
        DefaultExtensionManager manager = new DefaultExtensionManager(managedRegistry);
        assertThrows(IllegalArgumentException.class, () -> new AppGateway("ws://agent", "127.0.0.1", 0, "/ws",
                null, null, manager));
        AppGateway gateway = new AppGateway("ws://agent", "127.0.0.1", 0, "/ws",
                new NoopAgentClient(), new DefaultExtensionRegistry(new ExtensionConfig(
                        Map.of(), LoggerFactory.getLogger(getClass()))));
        gateway.shutdown();
        gateway.shutdown();
    }

    @Test
    @SuppressWarnings("unchecked")
    void defaultRuntimeAndConfiguredClientFactoriesUsePackagedConfiguration() throws Exception {
        AppGateway gateway = new AppGateway("ws://agent", "127.0.0.1", 0, "/ws");
        java.lang.reflect.Method method = AppGateway.class.getDeclaredMethod("agentClientConfig");
        method.setAccessible(true);
        Map<String, Object> clientConfig = (Map<String, Object>) method.invoke(null);
        assertEquals("websocket", clientConfig.get("type"));
        assertTrue(clientConfig.containsKey("agentos"));
        assertTrue(clientConfig.containsKey("channels"));

        WebChannelConfig web = new WebChannelConfig();
        GatewayServerConfig server = new GatewayServerConfig();
        RobotMessageRouter router = new RobotMessageRouter();
        assertNotNull(gateway.createWebChannel(web, router));
        assertNotNull(gateway.createGatewayServer(server, router));
        gateway.shutdown();
    }

    @Test
    void prepareWorkspaceMergesPackagedDefaultsIntoExistingMinimalConfig() throws Exception {
        Path originalHome = Paths.getUserHome();
        Paths.setUserHome(temporaryDirectory, false);
        try {
            Path config = Paths.getConfigFile();
            Files.createDirectories(config.getParent());
            Files.writeString(config, "setup_guide:\n  enabled: false\n");
            AppGateway gateway = new AppGateway("ws://agent", "127.0.0.1", 0, "/ws",
                    new NoopAgentClient(), new DefaultExtensionRegistry(new ExtensionConfig(
                            Map.of(), LoggerFactory.getLogger(getClass()))));

            gateway.prepareWorkspace();

            String migrated = Files.readString(config);
            assertTrue(migrated.contains("enabled: false"));
            assertTrue(migrated.contains("team_name: jiuwen_team"));
            gateway.shutdown();
        } finally {
            Paths.setUserHome(originalHome, false);
        }
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static final class NoopAgentClient implements AgentServerClient {
        @Override public CompletableFuture<Void> connect(String uri) { return CompletableFuture.completedFuture(null); }
        @Override public CompletableFuture<Void> disconnect() { return CompletableFuture.completedFuture(null); }
        @Override public void setOrUpdateServerConfig(Map<String, Object> config, Map<String, String> env) { }
        @Override public CompletableFuture<AgentResponse> sendRequest(E2AEnvelope envelope) {
            return CompletableFuture.completedFuture(null);
        }
        @Override public Stream<AgentResponseChunk> sendRequestStream(E2AEnvelope envelope) { return Stream.empty(); }
        @Override public void setServerPushHandler(
                Function<Map<String, Object>, CompletableFuture<Void>> handler) { }
    }

    private static final class TrackingChannel extends BaseChannel {
        private final AtomicInteger starts = new AtomicInteger();
        private final AtomicInteger stops = new AtomicInteger();
        private final boolean failStart;

        private TrackingChannel(boolean failStart) {
            super(Map.of(), new RobotMessageRouter());
            this.failStart = failStart;
        }

        @Override public CompletableFuture<Void> start() {
            starts.incrementAndGet();
            return failStart ? CompletableFuture.failedFuture(new IllegalStateException("start failed"))
                    : CompletableFuture.completedFuture(null);
        }

        @Override public CompletableFuture<Void> stop() {
            stops.incrementAndGet();
            return CompletableFuture.completedFuture(null);
        }
    }
}
