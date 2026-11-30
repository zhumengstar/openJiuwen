/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import com.openjiuwen.core.common.security.UserConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.common.RuntimeEnvironment;
import com.openjiuwen.swarm.common.SwarmException;
import com.openjiuwen.swarm.common.Version;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.WorkspaceBootstrap;
import com.openjiuwen.swarm.common.extensions.AgentServerClientExtension;
import com.openjiuwen.swarm.common.extensions.DefaultExtensionManager;
import com.openjiuwen.swarm.common.extensions.DefaultExtensionRegistry;
import com.openjiuwen.swarm.common.extensions.ExtensionConfig;
import com.openjiuwen.swarm.common.extensions.ExtensionManager;
import com.openjiuwen.swarm.common.extensions.ExtensionRegistry;
import com.openjiuwen.swarm.common.extensions.GatewayHookEvents;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.ReqMethod;
import com.openjiuwen.swarm.common.session.FileSessionStore;
import com.openjiuwen.swarm.common.project.FileProjectStore;
import com.openjiuwen.swarm.common.session.SessionStore;
import com.openjiuwen.swarm.gateway.channel_manager.BaseChannel;
import com.openjiuwen.swarm.gateway.channel_manager.ChannelManager;
import com.openjiuwen.swarm.gateway.channel_manager.RobotMessageRouter;
import com.openjiuwen.swarm.gateway.channel_manager.im_platforms.feishu.FeishuChannel;
import com.openjiuwen.swarm.gateway.channel_manager.im_platforms.feishu.FeishuConfig;
import com.openjiuwen.swarm.gateway.channel_manager.im_platforms.feishu.FeishuImAdapter;
import com.openjiuwen.swarm.gateway.channel_manager.im_platforms.wechat.WechatChannel;
import com.openjiuwen.swarm.gateway.channel_manager.im_platforms.wechat.WechatConfig;
import com.openjiuwen.swarm.gateway.channel_manager.protocol.acp.AcpGatewayBridge;
import com.openjiuwen.swarm.gateway.channel_manager.protocol.ssh.SshChannel;
import com.openjiuwen.swarm.gateway.channel_manager.protocol.ssh.SshChannelConfig;
import com.openjiuwen.swarm.gateway.channel_manager.protocol.ssh.SshRelayBroker;
import com.openjiuwen.swarm.gateway.channel_manager.web.WebChannel;
import com.openjiuwen.swarm.gateway.channel_manager.web.WebChannelConfig;
import com.openjiuwen.swarm.gateway.channel_manager.web.WebHandlers;
import com.openjiuwen.swarm.gateway.channel_manager.web.WebInboundDisposition;
import com.openjiuwen.swarm.gateway.channel_manager.web.ModelProbe;
import com.openjiuwen.swarm.gateway.cron.CronController;
import com.openjiuwen.swarm.gateway.cron.CronJobStore;
import com.openjiuwen.swarm.gateway.cron.CronSchedulerService;
import com.openjiuwen.swarm.gateway.heartbeat.GatewayHeartbeatService;
import com.openjiuwen.swarm.gateway.heartbeat.HeartbeatConfig;
import com.openjiuwen.swarm.gateway.message_handler.MessageHandler;
import com.openjiuwen.swarm.gateway.routing.AgentServerClient;
import com.openjiuwen.swarm.gateway.routing.AgentServerClientResolver;
import com.openjiuwen.swarm.gateway.routing.WebSocketAgentServerClient;
import com.openjiuwen.swarm.gateway.runtime.GatewayRuntime;
import com.openjiuwen.swarm.gateway.runtime.GatewayRuntimeAware;

/**
 * Standalone Gateway entry point for split deployment — connects to a remote AgentServer over WebSocket.
 *
 * <p>Bootstraps extensions, the AgentServer client, message pipelines, scheduled services,
 * channel management, and configured ingress channels. Shutdown closes these components in
 * reverse lifecycle order.
 *
 * @since 0.2.0
 */
public class AppGateway {

    private static final Logger LOG = LoggerFactory.getLogger(AppGateway.class);

    private static final double PROMPT_IDLE_FINALIZE_SECONDS = 3.0;
    private static final Set<String> WEB_FORWARD_ONLY = Set.of(
            "session.create", "session.delete", "session.fork", "session.rewind", "session.rebind_project",
            "team.templates.list", "team.bindings.list", "team.binding.create", "team.session.bind", "team.delete",
            "team.snapshot", "team.members.get", "team.history.get", "team.mq.publish", "team.external_event",
            "team.human.message",
            "designer.workspace.create", "designer.workspace.get", "designer.workspace.session.create",
            "designer.workspace.session.compose", "designer.graph.get", "designer.graph.list",
            "designer.graph.save", "designer.graph.patch", "designer.media.capabilities",
            "designer.run.start", "designer.run.get", "designer.run.pause", "designer.run.cancel",
            "agent_templates.list", "agent_groups.show");
    private static final Set<String> WEB_FORWARD_AND_ACK = Set.of(
            "chat.send", "chat.interrupt", "history.get", "session.kvc.prepare", "session.switch");

    private final String agentServerUrl;
    private final String webHost;
    private final int webPort;
    private final String webPath;

    private volatile boolean running = false;
    private volatile boolean channelsStarted = false;
    private final CountDownLatch shutdownLatch = new CountDownLatch(1);

    private volatile AgentServerClient agentClient;
    private final AgentServerClient injectedAgentClient;
    private final ExtensionRegistry extensionRegistry;
    private final ExtensionManager extensionManager;
    private final boolean ownsExtensionRuntime;
    private volatile boolean extensionRuntimeLoaded;
    private volatile boolean gatewayStartedHookTriggered;
    private volatile MessageHandler messageHandler;
    private volatile ChannelManager channelManager;
    private volatile RobotMessageRouter router;
    private volatile WebChannel webChannel;
    private volatile SessionStore sessionStore;
    private volatile GatewayServer gatewayServer;
    private volatile SshChannel sshChannel;
    private final SshRelayBroker sshRelayBroker = new SshRelayBroker();
    private final List<GatewayRuntimeAware> boundRuntimeExtensions = new ArrayList<>();
    private volatile GatewayHeartbeatService heartbeatService;
    private volatile CronSchedulerService cronScheduler;
    private volatile CronController cronController;

    /**
     * @param agentServerUrl AgentServer WebSocket URL
     * @param webHost       WebChannel bind host
     * @param webPort       WebChannel bind port
     * @param webPath       WebChannel ws path
     * @since 0.2.0
     */
    public AppGateway(String agentServerUrl, String webHost, int webPort, String webPath) {
        this(agentServerUrl, webHost, webPort, webPath, null, null);
    }

    /**
     * Construct a gateway with explicit runtime dependencies.
     *
     * @param agentServerUrl endpoint passed to the selected client
     * @param webHost WebChannel bind host
     * @param webPort WebChannel bind port
     * @param webPath WebChannel path
     * @param agentClient optional pre-built client
     * @param extensionRegistry optional extension registry
     */
    public AppGateway(String agentServerUrl, String webHost, int webPort, String webPath,
            AgentServerClient agentClient, ExtensionRegistry extensionRegistry) {
        this(agentServerUrl, webHost, webPort, webPath, agentClient, extensionRegistry, null);
    }

    /**
     * Construct a gateway with an optionally managed extension runtime.
     *
     * <p>When both extension arguments are {@code null}, the gateway creates and owns the default runtime. When a
     * registry is supplied without a manager, its lifecycle remains owned by the caller.
     */
    public AppGateway(String agentServerUrl, String webHost, int webPort, String webPath,
            AgentServerClient agentClient, ExtensionRegistry extensionRegistry, ExtensionManager extensionManager) {
        this.agentServerUrl = agentServerUrl;
        this.webHost = webHost;
        this.webPort = webPort;
        this.webPath = webPath;
        this.injectedAgentClient = agentClient;
        if (extensionRegistry == null && extensionManager == null) {
            DefaultExtensionRegistry defaultRegistry = new DefaultExtensionRegistry(new ExtensionConfig(
                    safeRootConfig(), LoggerFactory.getLogger("com.openjiuwen.swarm.extensions")));
            this.extensionRegistry = defaultRegistry;
            this.extensionManager = new DefaultExtensionManager(defaultRegistry);
            this.ownsExtensionRuntime = true;
        } else {
            if (extensionRegistry == null) {
                throw new IllegalArgumentException("extensionRegistry is required when extensionManager is supplied");
            }
            this.extensionRegistry = extensionRegistry;
            this.extensionManager = extensionManager;
            this.ownsExtensionRuntime = extensionManager != null;
        }
    }

    // ── main entry point ───────────────────────────────

    /**
     * CLI entry point. Parses arguments, resolves env/defaults, and runs the gateway.
     *
     * @param args command-line arguments
     * @since 0.2.0
     */
    public static void main(String[] args) {
        if (!Boolean.parseBoolean(System.getProperty("openjiuwen.example.quietLog", "false"))) {
            UserConfig.setIsSensitive(false);
        }
        LOG.info("jiuwenswarm-gateway v{}", Version.VERSION);

        String agentServerUrl = null;
        String webHost = null;
        Integer webPort = null;
        String webPath = null;
        String name = null;
        String dotenv = null;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--agent-server-url", "-u" -> {
                    if (i + 1 < args.length) {
                        agentServerUrl = args[++i];
                    }
                }
                case "--host", "-H" -> {
                    if (i + 1 < args.length) {
                        webHost = args[++i];
                    }
                }
                case "--port", "-p" -> {
                    if (i + 1 < args.length) {
                        webPort = Integer.parseInt(args[++i]);
                    }
                }
                case "--web-path" -> {
                    if (i + 1 < args.length) {
                        webPath = args[++i];
                    }
                }
                case "--name" -> {
                    if (i + 1 < args.length) {
                        name = args[++i];
                    }
                }
                case "--dotenv" -> {
                    if (i + 1 < args.length) {
                        dotenv = args[++i];
                    }
                }
                case "--help", "-h" -> {
                    printUsage();
                    return;
                }
                default -> {
                    if (!args[i].startsWith("-") && i == 0 && name == null) {
                        name = args[i];
                    }
                }
            }
        }

        if (dotenv != null && !dotenv.isBlank()) {
            System.setProperty(RuntimeEnvironment.DOTENV_PATH_PROPERTY,
                    Path.of(dotenv).toAbsolutePath().normalize().toString());
        }

        // Resolve defaults from environment and the selected dotenv file.
        String defaultHost = envOr("AGENT_SERVER_HOST", "127.0.0.1");
        String defaultPort = envOr("AGENT_SERVER_PORT", envOr("AGENT_PORT", "18093"));
        String resolvedAgentServerUrl = agentServerUrl != null ? agentServerUrl
                : envOr("AGENT_SERVER_URL", "ws://" + defaultHost + ":" + defaultPort + "/ws");
        String resolvedWebHost = webHost != null ? webHost : envOr("WEB_HOST", "127.0.0.1");
        int resolvedWebPort = webPort != null ? webPort : Integer.parseInt(envOr("WEB_PORT", "18999"));
        String resolvedWebPath = webPath != null ? webPath : envOr("WEB_PATH", "/ws");

        LOG.info("AgentServer URL: {}", resolvedAgentServerUrl);
        LOG.info("WebChannel: {}:{}{}", resolvedWebHost, resolvedWebPort, resolvedWebPath);

        AppGateway app = new AppGateway(resolvedAgentServerUrl, resolvedWebHost, resolvedWebPort, resolvedWebPath);
        try {
            app.run();
        } catch (Exception e) {
            LOG.error("Gateway failed: {}", e.getMessage());
        }
    }

    private static void printUsage() {
        LOG.info("jiuwenswarm-gateway v{} — Start JiuwenClaw Gateway + Channels\n"
                + "(split deployment; connects to jiuwenswarm-agentserver).\n\n"
                + "Usage: jiuwenswarm-gateway [options]\n\n"
                + "Options:\n"
                + "  -u, --agent-server-url <URL>   AgentServer WebSocket URL\n"
                + "                                 (default: AGENT_SERVER_URL or ws://AGENT_SERVER_HOST:AGENT_SERVER_PORT/ws)\n"
                + "  -H, --host <HOST>             WebChannel bind host (default: WEB_HOST or 127.0.0.1)\n"
                + "  -p, --port <PORT>             WebChannel bind port (default: WEB_PORT or 18999)\n"
                + "      --gateway-port <PORT>     Gateway server bind port (default: GATEWAY_PORT or 19002)\n"
                + "      --web-path <PATH>         WebChannel ws path (default: WEB_PATH or /ws)\n"
                + "      --name <name>             Start a named instance from instances.yaml\n"
                + "      --dotenv <path>           Load environment from .env file\n"
                + "  -h, --help                    Show this help message",
                Version.VERSION);
    }

    // ── run ─────────────────────────────────────────────

    /**
     * Boot the gateway process and run until shutdown.
     *
     * <p>Sequence: prepare workspace → connect AgentServer → init MessageHandler → init ChannelManager
     * → start WebChannel → start IM channels → start heartbeat → await shutdown.
     *
     * @since 0.2.0
     */
    public void run() throws Exception {
        running = true;
        try {
            prepareWorkspace();
            startExtensionRuntime();
            connectAgentServer();
            initMessageHandler();
            initChannelManager();
            startWebChannel();
            startImChannels();
            startGatewayServer();
            bindExtensionRuntime();
            channelManager.start().join();
            channelsStarted = true;
            startHeartbeat();
            startCronScheduler();
            triggerGatewayStarted();
        } catch (Exception error) {
            shutdown();
            throw error;
        }
        LOG.info("Gateway started successfully. Press Ctrl+C to stop.");

        // Await shutdown signal
        Thread shutdownHook = new Thread(this::shutdown, "gateway-shutdown");
        shutdownHook.setUncaughtExceptionHandler((t, e) ->
                LOG.error("Uncaught exception in shutdown hook {}", t.getName(), e));
        Runtime.getRuntime().addShutdownHook(shutdownHook);
        try {
            shutdownLatch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        shutdown();
    }

    // ── boot steps ───────────────────────────────────────

    void prepareWorkspace() {
        Path workspaceDir = Paths.getUserWorkspaceDir();
        LOG.info("Workspace dir: {}", workspaceDir);
        WorkspaceBootstrap.prepareWorkspace(false, null, workspaceDir);
    }

    private void connectAgentServer() throws Exception {
        int maxRetries = Integer.parseInt(envOr("AGENT_CONNECT_RETRY", "20"));
        double interval = Double.parseDouble(envOr("AGENT_CONNECT_RETRY_INTERVAL", "3.0"));
        LOG.info("Connecting to AgentServer: {} (max_retries={} interval={})",
                agentServerUrl, maxRetries, interval);

        AgentServerClient extensionClient = null;
        AgentServerClientExtension<?> clientExtension = extensionRegistry.getAgentServerClientExtension();
        if (clientExtension != null && clientExtension.getClient() instanceof AgentServerClient selected) {
            extensionClient = selected;
        }
        agentClient = injectedAgentClient != null ? injectedAgentClient
                : extensionClient != null ? extensionClient : AgentServerClientResolver.resolve(agentClientConfig());
        for (int i = 0; i < maxRetries; i++) {
            try {
                agentClient.connect(agentServerUrl).get((long) (interval * 1000 + 5000), TimeUnit.MILLISECONDS);
                LOG.info("Connected to AgentServer");
                return;
            } catch (Exception e) {
                LOG.warn("AgentServer connect attempt {}/{} failed: {}", i + 1, maxRetries, e.getMessage());
                if (i < maxRetries - 1) {
                    Thread.sleep((long) (interval * 1000));
                }
            }
        }
        throw new SwarmException("Failed to connect to AgentServer after " + maxRetries + " retries");
    }

    private void initMessageHandler() {
        messageHandler = MessageHandler.getInstance(agentClient, extensionRegistry);
        messageHandler.startForwarding();
        LOG.info("MessageHandler initialized and forwarding started");
    }

    private void initChannelManager() {
        router = new RobotMessageRouter();
        channelManager = new ChannelManager(messageHandler, channelConfig());
        messageHandler.setChannelManager(channelManager);
        LOG.info("ChannelManager + router initialized");
    }

    private void startWebChannel() {
        WebChannelConfig webConfig = new WebChannelConfig();
        webConfig.setEnabled(true);
        webConfig.setHost(webHost);
        webConfig.setPort(webPort);
        webConfig.setPath(webPath);
        // Optional static frontend dir (packaged desktop mode). In-process
        // desktop launches set the system property; standalone gateway runs
        // can use the WEB_STATIC_DIR env var. In dev the Vite dev server
        // serves the frontend and this stays null.
        String staticDir = System.getProperty("web.static.dir");
        if (staticDir == null || staticDir.isBlank()) {
            staticDir = envOr("WEB_STATIC_DIR", null);
        }
        webConfig.setStaticDir(staticDir);
        if (webConfig.getStaticDir() != null) {
            LOG.info("WebChannel static dir: {}", webConfig.getStaticDir());
        }
        webChannel = createWebChannel(webConfig, router);
        sessionStore = new FileSessionStore();
        FileProjectStore projectStore = new FileProjectStore(Paths.getAgentRootDir().resolve("projects.json"),
                Paths.getAgentRootDir().resolve("workspace"));
        WebHandlers.register(new WebHandlers.WebHandlersBindParams(webChannel, agentClient,
                messageHandler, channelManager, null, heartbeatService, cronController, null, sessionStore,
                ModelProbe.agentCore(), projectStore));
        webChannel.onMessage(msg -> {
            String method = inboundMethod(msg);
            if (!WEB_FORWARD_ONLY.contains(method) && !WEB_FORWARD_AND_ACK.contains(method)) {
                return CompletableFuture.completedFuture(WebInboundDisposition.CONTINUE_LOCAL);
            }
            messageHandler.publishUserMessagesNowait(normalizeGatewayMessage(msg));
            WebInboundDisposition disposition = WEB_FORWARD_ONLY.contains(method)
                    ? WebInboundDisposition.HANDLED : WebInboundDisposition.CONTINUE_LOCAL;
            return CompletableFuture.completedFuture(disposition);
        });
        channelManager.registerChannel("web", webChannel);
        LOG.info("WebChannel configured: {}:{}{}", webHost, webPort, webPath);
    }

    private void startImChannels() {
        channelConfig().forEach((channelId, value) -> {
            if (value instanceof Map<?, ?> raw) {
                Map<String, Object> typed = new LinkedHashMap<>();
                raw.forEach((key, item) -> typed.put(String.valueOf(key), item));
                if (!"web".equals(channelId)) applyChannelConfig(channelId, typed);
            }
        });
    }

    private void startHeartbeat() {
        String intervalStr = envOr("HEARTBEAT_INTERVAL", "60");
        HeartbeatConfig hbConfig = new HeartbeatConfig(Double.parseDouble(intervalStr));
        String relayChannelId = envOr("HEARTBEAT_RELAY_CHANNEL_ID", "web");
        hbConfig.setRelayChannelId(relayChannelId);
        String timeoutStr = envOr("HEARTBEAT_TIMEOUT", "");
        if (!timeoutStr.isEmpty()) {
            hbConfig.setTimeoutSeconds(Double.parseDouble(timeoutStr));
        }
        heartbeatService = new GatewayHeartbeatService(agentClient, hbConfig, messageHandler);
        heartbeatService.start();
        LOG.info("Heartbeat service started (interval={}s, relay_channel={})", intervalStr, relayChannelId);
    }

    private void startCronScheduler() {
        CronJobStore store = new CronJobStore();
        cronScheduler = new CronSchedulerService(store, agentClient, messageHandler);
        cronController = CronController.getInstance(store, cronScheduler);
        messageHandler.setCronController(cronController);
        cronScheduler.start().join();
        LOG.info("Cron scheduler started: {}", store.getPath());
    }

    private void startGatewayServer() {
        GatewayServerConfig gsConfig = new GatewayServerConfig();
        gsConfig.setEnabled(true);
        gsConfig.setHost(envOr("GATEWAY_HOST", "127.0.0.1"));
        gsConfig.setPort(Integer.parseInt(envOr("GATEWAY_PORT", "19002")));

        // ACP route
        RouteConfig acpRoute = new RouteConfig("/acp", "acp");
        gsConfig.getRoutes().put("/acp", acpRoute);

        // TUI route
        RouteConfig tuiRoute = new RouteConfig("/cli", "tui");
        gsConfig.getRoutes().put("/cli", tuiRoute);

        gatewayServer = createGatewayServer(gsConfig, router);
        gatewayServer.onMessage(msg -> {
            if (messageHandler != null) {
                messageHandler.publishUserMessagesNowait(normalizeGatewayMessage(msg));
            }
        });
        channelManager.registerChannel("tui", gatewayServer);
        channelManager.registerChannel("acp", gatewayServer);
    }

    // ── shutdown ────────────────────────────────────────

    /**
     * Shut down all subsystems in reverse order.
     *
     * @since 0.2.0
     */
    public synchronized void shutdown() {
        if (!running && !extensionRuntimeLoaded) {
            return;
        }
        running = false;
        channelsStarted = false;
        LOG.info("Shutting down gateway...");

        if (gatewayStartedHookTriggered) {
            triggerGatewayStopped();
        }

        if (cronScheduler != null) {
            cronScheduler.stop().join();
            cronScheduler = null;
            cronController = null;
            CronController.resetInstance();
        }

        if (heartbeatService != null) {
            heartbeatService.stop();
            heartbeatService = null;
        }

        unbindExtensionRuntime();

        if (channelManager != null) {
            try {
                channelManager.stop().get(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                LOG.warn("ChannelManager stop failed: {}", e.getMessage());
            }
            channelManager = null;
        }

        // Stop MessageHandler
        if (messageHandler != null) {
            messageHandler.stopForwarding().join();
            messageHandler.closeHooks();
        }

        // Disconnect AgentServer
        if (agentClient != null) {
            try {
                agentClient.disconnect().join();
            } catch (Exception e) {
                LOG.warn("AgentServer disconnect failed: {}", e.getMessage());
            }
        }

        stopExtensionRuntime();

        shutdownLatch.countDown();
        LOG.info("Gateway shutdown complete");
    }

    void startExtensionRuntime() {
        if (extensionRuntimeLoaded || extensionManager == null) return;
        extensionManager.loadAllExtensions().join();
        extensionRuntimeLoaded = true;
    }

    void triggerGatewayStarted() {
        extensionRegistry.trigger(GatewayHookEvents.GATEWAY_STARTED, this).join();
        gatewayStartedHookTriggered = true;
    }

    void triggerGatewayStopped() {
        if (!gatewayStartedHookTriggered) return;
        try {
            extensionRegistry.trigger(GatewayHookEvents.GATEWAY_STOPPED, this).join();
        } catch (RuntimeException error) {
            LOG.warn("Gateway extension shutdown hook failed: {}", error.getMessage());
        } finally {
            gatewayStartedHookTriggered = false;
        }
    }

    void stopExtensionRuntime() {
        if (!extensionRuntimeLoaded || extensionManager == null) return;
        try {
            extensionManager.shutdownAllExtensions().join();
        } finally {
            extensionRuntimeLoaded = false;
        }
    }

    // ── channel management ──────────────────────────────

    /**
     * Apply a channel config and start/stop/restart the affected channel.
     *
     * <p>Mirrors Python's {@code _apply_channel_config} closure inside {@code _run}.
     *
     * @param channelId channel id
     * @param conf      channel config dict
     * @since 0.2.0
     */
    public void applyChannelConfig(String channelId, Map<String, Object> conf) {
        if (!isChannelEnabled(conf)) {
            stopChannel(channelId);
            return;
        }
        switch (channelId) {
            case "feishu", "feishu_enterprise" -> applyFeishuConfig(channelId, conf);
            case "wechat" -> applyWechatConfig(conf);
            case "ssh" -> applySshConfig(conf);
            default -> LOG.warn("Unknown channel: {}", channelId);
        }
    }

    private void applyFeishuConfig(String channelId, Map<String, Object> conf) {
        FeishuConfig feishuConfig = new FeishuConfig();
        feishuConfig.setEnabled(toBool(conf.get("enabled"), false));
        feishuConfig.setAppId(strOrEmpty(conf.get("app_id")));
        feishuConfig.setAppSecret(strOrEmpty(conf.get("app_secret")));
        feishuConfig.setBotName(strOrEmpty(conf.get("bot_name")));
        feishuConfig.setMyUserId(strOrEmpty(conf.get("my_user_id")));
        feishuConfig.setGroupDigitalAvatar(toBool(conf.get("group_digital_avatar"), false));
        feishuConfig.setEnableMemory(toBool(conf.get("enable_memory"), false));
        feishuConfig.setEnableStreaming(toBool(conf.get("enable_streaming"), true));

        FeishuImAdapter adapter = new FeishuImAdapter(null, feishuConfig.getMyUserId(), feishuConfig.getBotName());
        FeishuChannel channel = new FeishuChannel(feishuConfig, router, adapter);
        channel.onMessage(msg -> {
            if (messageHandler != null) {
                messageHandler.publishUserMessagesNowait(normalizeGatewayMessage(msg));
            }
        });
        replaceChannel(channelId, channel);
        LOG.info("Feishu channel configured: {}", channelId);
    }

    private void applyWechatConfig(Map<String, Object> conf) {
        WechatConfig wechatConfig = new WechatConfig();
        wechatConfig.setEnabled(toBool(conf.get("enabled"), false));
        wechatConfig.setBaseUrl(strOrEmpty(conf.get("base_url")));
        if (wechatConfig.getBaseUrl().isEmpty()) {
            wechatConfig.setBaseUrl("https://ilinkai.weixin.qq.com");
        }
        wechatConfig.setBotToken(strOrEmpty(conf.get("bot_token")));
        wechatConfig.setAutoLogin(toBool(conf.get("auto_login"), true));
        wechatConfig.setEnableStreaming(toBool(conf.get("enable_streaming"), true));

        WechatChannel channel = new WechatChannel(wechatConfig, router);
        channel.onMessage(msg -> {
            if (messageHandler != null) {
                messageHandler.publishUserMessagesNowait(normalizeGatewayMessage(msg));
            }
        });
        replaceChannel("wechat", channel);
        LOG.info("Wechat channel configured");
    }

    /**
     * Apply SSH channel config — mirrors Python's {@code _apply_channel_config} ssh branch.
     *
     * <p>Starts an {@link com.openjiuwen.swarm.gateway.channel_manager.protocol.ssh.SshChannel}
     * that accepts SSH connections and relays them to MessageHandler as {@code ssh.relay} requests.
     *
     * @param conf raw channel config map
     * @since 0.2.0
     */
    private void applySshConfig(Map<String, Object> conf) {
        SshChannelConfig sshConfig = SshChannelConfig.fromDict(conf);
        if (!sshConfig.isEnabled()) {
            LOG.info("[App] channels.ssh disabled, SshChannel disabled");
            return;
        }
        SshChannel replacement = new SshChannel(sshConfig, router, null, sshRelayBroker);
        replacement.onMessage(msg -> {
            if (messageHandler != null) {
                messageHandler.publishUserMessagesNowait(normalizeGatewayMessage(msg));
            }
        });
        replaceChannel("ssh", replacement);
        this.sshChannel = replacement;
    }

    /** Replace one transport without leaving duplicate registrations or a stopped live entry. */
    synchronized void replaceChannel(String channelId, BaseChannel replacement) {
        if (channelManager == null) {
            throw new IllegalStateException("ChannelManager is not initialized");
        }
        stopChannel(channelId);
        channelManager.registerChannel(channelId, replacement);
        if (channelsStarted) {
            try {
                replacement.start().join();
            } catch (RuntimeException error) {
                channelManager.unregisterChannel(channelId);
                throw error;
            }
        }
    }

    private synchronized void stopChannel(String channelId) {
        if (channelManager == null) return;
        BaseChannel channel = channelManager.getChannel(channelId);
        if (channel != null) channel.stop().join();
        channelManager.unregisterChannel(channelId);
        if ("ssh".equals(channelId)) sshChannel = null;
    }

    private boolean isChannelEnabled(Map<String, Object> conf) {
        return toBool(conf.get("enabled"), false);
    }

    // ── message normalization ───────────────────────────

    /**
     * Normalize an inbound gateway Message (canonicalize req_method, set query from content, compute is_stream).
     *
     * <p>Mirrors Python's {@code _normalize_gateway_message}.
     *
     * @param msg the raw inbound message
     * @return normalized message (may be the same object, mutated)
     * @since 0.2.0
     */
    public static Message normalizeGatewayMessage(Message msg) {
        // Set query from content if missing
        if (msg.getParams() != null) {
            Object content = msg.getParams().get("content");
            if (content instanceof String s && !s.isEmpty() && !msg.getParams().containsKey("query")) {
                msg.getParams().put("query", s);
            }
        }
        // CHAT_RESUME → CHAT_CANCEL (Python coerces)
        if (msg.getReqMethod() != null && "chat.resume".equals(msg.getReqMethod().value())) {
            msg.setReqMethod(ReqMethod.CHAT_CANCEL);
        }
        if (msg.getReqMethod() == ReqMethod.CHAT_SEND || msg.getReqMethod() == ReqMethod.HISTORY_GET) {
            msg.setStream(true);
            if (msg.getParams() != null) {
                msg.getParams().put("is_stream", true);
            }
        }
        return msg;
    }

    private static String inboundMethod(Message message) {
        if (message.getReqMethod() != null) {
            return message.getReqMethod().value();
        }
        Object raw = message.getMetadata() == null ? null : message.getMetadata().get("method");
        return raw == null ? "" : String.valueOf(raw);
    }

    // ── util ─────────────────────────────────────────────

    private static String envOr(String key, String def) {
        String val = RuntimeEnvironment.get(key);
        return val != null && !val.isEmpty() ? val : def;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> agentClientConfig() {
        try {
            Map<String, Object> rootConfig = Config.getConfig();
            Object gateway = rootConfig.get("gateway");
            if (gateway instanceof Map<?, ?> gatewayMap) {
                Object client = gatewayMap.get("agent_client");
                if (client instanceof Map<?, ?> clientMap) {
                    Map<String, Object> result = new LinkedHashMap<>();
                    clientMap.forEach((key, value) -> result.put(String.valueOf(key), value));
                    Object agentos = gatewayMap.get("agentos");
                    if (agentos instanceof Map<?, ?> agentosMap) {
                        Map<String, Object> agentosConfig = new LinkedHashMap<>();
                        agentosMap.forEach((key, value) -> agentosConfig.put(String.valueOf(key), value));
                        result.put("agentos", agentosConfig);
                    }
                    Object channels = rootConfig.get("channels");
                    if (channels instanceof Map<?, ?> channelMap) {
                        Map<String, Object> channelConfig = new LinkedHashMap<>();
                        channelMap.forEach((key, value) -> channelConfig.put(String.valueOf(key), value));
                        result.put("channels", channelConfig);
                    }
                    // Persisted configs created by an older WebUI may only contain agent_client.
                    // Keep the resolver shape stable without inventing enabled endpoints.
                    result.putIfAbsent("agentos", Map.of());
                    result.putIfAbsent("channels", Map.of());
                    return result;
                }
            }
        } catch (RuntimeException error) {
            LOG.warn("Unable to read gateway.agent_client config; using websocket defaults: {}", error.getMessage());
        }
        return Map.of("type", "websocket", "agentos", Map.of(), "channels", Map.of());
    }

    private static Map<String, Object> safeRootConfig() {
        try {
            return Config.getConfig();
        } catch (RuntimeException error) {
            LOG.warn("Unable to load extension root config; using an empty config: {}", error.getMessage());
            return Map.of();
        }
    }

    private Map<String, Object> channelConfig() {
        Object channels = safeRootConfig().get("channels");
        if (!(channels instanceof Map<?, ?> raw)) return Map.of();
        Map<String, Object> result = new LinkedHashMap<>();
        raw.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }

    private void bindExtensionRuntime() {
        GatewayRuntime runtime = new GatewayRuntime(channelManager, gatewayServer, sshRelayBroker,
                sshChannel == null ? null : sshChannel.getKeyIssuer());
        for (var extension : extensionRegistry.getExtensions()) {
            if (extension instanceof GatewayRuntimeAware aware) {
                aware.bindGatewayRuntime(runtime).join();
                boundRuntimeExtensions.add(aware);
            }
        }
    }

    private void unbindExtensionRuntime() {
        for (int i = boundRuntimeExtensions.size() - 1; i >= 0; i--) {
            try {
                boundRuntimeExtensions.get(i).unbindGatewayRuntime().join();
            } catch (RuntimeException error) {
                LOG.warn("Gateway runtime unbind failed: {}", error.getMessage());
            }
        }
        boundRuntimeExtensions.clear();
    }

    private static boolean toBool(Object value, boolean def) {
        if (value == null) {
            return def;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s) {
            return Boolean.parseBoolean(s);
        }
        return def;
    }

    private static String strOrEmpty(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    WebChannel createWebChannel(WebChannelConfig config, RobotMessageRouter messageRouter) {
        return new WebChannel(config, messageRouter);
    }

    GatewayServer createGatewayServer(GatewayServerConfig config, RobotMessageRouter messageRouter) {
        return new GatewayServer(config, messageRouter);
    }
}
