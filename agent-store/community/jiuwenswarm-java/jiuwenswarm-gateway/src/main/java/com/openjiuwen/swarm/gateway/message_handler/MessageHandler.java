/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.message_handler;

import com.openjiuwen.swarm.common.HooksConfig;
import com.openjiuwen.swarm.common.SwarmException;
import com.openjiuwen.swarm.common.e2a.E2AConstants;
import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.common.concurrent.Threads;
import com.openjiuwen.swarm.common.e2a.GatewayNormalize;
import com.openjiuwen.swarm.common.e2a.WireCodec;
import com.openjiuwen.swarm.common.extensions.ExtensionRegistry;
import com.openjiuwen.swarm.common.extensions.GatewayChatHookContext;
import com.openjiuwen.swarm.common.extensions.GatewayHookEvents;
import com.openjiuwen.swarm.common.extensions.SessionOpsService;
import com.openjiuwen.swarm.common.schema.EventType;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.Mode;
import com.openjiuwen.swarm.common.schema.ReqMethod;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;
import com.openjiuwen.swarm.common.security.CryptoProvider;
import com.openjiuwen.swarm.gateway.channel_manager.ChannelType;
import com.openjiuwen.swarm.gateway.hooks.GatewayHookHandler;
import com.openjiuwen.swarm.gateway.message_handler.command_parser.ParsedChannelControl;
import com.openjiuwen.swarm.gateway.message_handler.command_parser.ParsedControlAction;
import com.openjiuwen.swarm.gateway.message_handler.command_parser.SlashCommandParser;
import com.openjiuwen.swarm.gateway.routing.AgentServerClient;
import com.openjiuwen.swarm.gateway.routing.SessionMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Central message dispatcher between channels and the agent pipeline.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.message_handler.message_handler.MessageHandler}. The class
 * maintains two queues (user messages inbound from channels, robot messages outbound to channels) and runs a single
 * forward loop on a named daemon thread that consumes user messages, dispatches them to the {@link AgentServerClient}, and
 * publishes responses back to the robot queue.
 *
 * <p>Singleton: constructed once via {@link #MessageHandler(AgentServerClient)} or {@link #getInstance(AgentServerClient)}.
 * The constructor is idempotent — subsequent constructions return the existing instance.
 *
 * <h2>Key mechanisms</h2>
 * <ul>
 *   <li><b>Dual queue</b> — {@code userMessages} (inbound) and {@code robotMessages} (outbound), both
 *       {@link LinkedBlockingQueue}.</li>
 *   <li><b>Forward loop</b> — single daemon thread; dequeues, intercepts slash commands, applies channel state,
 *       dispatches to agent (stream / non-stream-parallel / non-stream-serial).</li>
 *   <li><b>E2A conversion</b> — {@link #messageToE2a(Message)}, {@link #responseToMessage}, {@link #chunkToMessage}.</li>
 *   <li><b>Slash command interception</b> — {@code /new_session}, {@code /mode}, {@code /switch}, {@code /skills list},
 *       {@code /branch}, {@code /rewind} on IM channels (feishu/xiaoyi/dingtalk/whatsapp/wecom/wechat).</li>
 *   <li><b>ACP session aliasing</b> — resolves external ACP session ids to internal jiuwenclaw session ids.</li>
 *   <li><b>@file parsing</b> — inlines {@code @path} file references into chat content.</li>
 *   <li><b>Streaming</b> — {@link #processStream} iterates chunks, handles cancellation, emits synthetic finals.</li>
 *   <li><b>Evolution approval state machine</b> — tracks pending skill-evolution approvals, auto-accepts superseded
 *       ones, re-enqueues queued supplement input on resolution.</li>
 * </ul>
 *
 * <p>Optional integrations are supplied at runtime:
 * <ul>
 *   <li>{@code rewind_session} → {@link SessionOpsService#rewindSession(String, int)} (injected, nullable).</li>
 *   <li>{@code ExtensionRegistry.trigger} → {@link ExtensionRegistry#trigger(String, Object)} (looked up via
 *       {@link ExtensionRegistry#getInstance()}, nullable).</li>
 *   <li>Inbound/outbound pipelines → {@link Function} fields (nullable, set via setters).</li>
 * </ul>
 *
 * @since 0.2.0
 */
public class MessageHandler {

    private static final Logger LOG = LoggerFactory.getLogger(MessageHandler.class);
    private static final SecureRandom RNG = new SecureRandom();

    // Module constants
    private static final String ACP_CHANNEL_ID = "acp";
    private static final String ACP_ORIGINAL_SESSION_ID_KEY = "acp_original_session_id";
    private static final int DEFAULT_INLINE_FILE_SIZE_LIMIT = 128 * 1024;
    private static final List<String> KNOWN_JIUWENCLAW_SESSION_PREFIXES = List.of(
            "sess_", "tui_", "acp_", "cron_", "feishu_", "wechat_", "xiaoyi_", "dingtalk_",
            "wecom_", "telegram_", "discord_", "whatsapp_");

    // Singleton
    private static volatile MessageHandler instance;

    private final boolean singletonInitialized;
    private final AgentServerClient agentClient;
    private final ExtensionRegistry extensionRegistry;
    private final GatewayHookHandler gatewayHookHandler;
    private final LinkedBlockingQueue<Message> userMessages = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<Message> robotMessages = new LinkedBlockingQueue<>();
    private volatile boolean running = false;
    private Thread forwardThread;
    private final Map<String, Thread> streamTasks = new ConcurrentHashMap<>();
    private final Map<String, String> streamSessions = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> streamMetadata = new ConcurrentHashMap<>();
    private final Map<String, String> streamModes = new ConcurrentHashMap<>();
    private final Map<String, String> pendingEvolutionApproval = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> queuedSupplementInput = new ConcurrentHashMap<>();
    private final Set<String> sessionEvolutionInProgress = ConcurrentHashMap.newKeySet();
    private final Map<String, String> acpSessionAliases = new ConcurrentHashMap<>();
    private final ReentrantLock acpSessionAliasLock = new ReentrantLock();
    private final Set<String> controlChannelTypes;
    private final Set<String> sessionMapChannelTypes;
    private final Map<String, ChannelControlState> channelStates = new ConcurrentHashMap<>();
    private final SessionMap sessionMap;
    private volatile Object cronController;
    private volatile com.openjiuwen.swarm.gateway.channel_manager.ChannelManager channelManager;
    private final com.openjiuwen.swarm.gateway.routing.SessionSharing.SessionSharingRegistry sessionSharing =
            new com.openjiuwen.swarm.gateway.routing.SessionSharing.SessionSharingRegistry();
    private final JoinExitHandlers joinExit = new JoinExitHandlers(this);
    private Function<Message, CompletableFuture<Boolean>> inboundPipeline;
    private Function<Message, CompletableFuture<Void>> outboundPipeline;
    private final ExecutorService async = Threads.newCachedDaemonExecutor("message-handler-async-");

    /**
     * Construct (or return) the singleton.
     *
     * <p>Mirrors Python {@code __new__} + {@code __init__} with boolean guard. The constructor body runs only once;
     * subsequent calls are no-ops that return the existing instance.
     *
     * @param agentClient agent server client
     * @since 0.2.0
     */
    public MessageHandler(AgentServerClient agentClient) {
        this(agentClient, null);
    }

    /**
     * Construct the singleton with an explicitly injected extension registry.
     *
     * @param agentClient agent server client
     * @param extensionRegistry extension registry, nullable when extensions are disabled
     */
    public MessageHandler(AgentServerClient agentClient, ExtensionRegistry extensionRegistry) {
        MessageHandler existing = instance;
        if (existing != null) {
            this.singletonInitialized = true;
            this.agentClient = existing.agentClient;
            this.extensionRegistry = existing.extensionRegistry;
            this.gatewayHookHandler = existing.gatewayHookHandler;
            this.sessionMap = existing.sessionMap;
            this.controlChannelTypes = existing.controlChannelTypes;
            this.sessionMapChannelTypes = existing.sessionMapChannelTypes;
            return;
        }
        synchronized (MessageHandler.class) {
            if (instance != null) {
                MessageHandler cur = instance;
                this.singletonInitialized = true;
                this.agentClient = cur.agentClient;
                this.extensionRegistry = cur.extensionRegistry;
                this.gatewayHookHandler = cur.gatewayHookHandler;
                this.sessionMap = cur.sessionMap;
                this.controlChannelTypes = cur.controlChannelTypes;
                this.sessionMapChannelTypes = cur.sessionMapChannelTypes;
                return;
            }
            this.singletonInitialized = true;
            this.agentClient = Objects.requireNonNull(agentClient, "agentClient");
            this.extensionRegistry = extensionRegistry;
            this.gatewayHookHandler = createGatewayHookHandler();
            this.sessionMap = new SessionMap();
            Set<String> cct = new HashSet<>();
            cct.add(ChannelType.FEISHU.value());
            cct.add(ChannelType.XIAOYI.value());
            cct.add(ChannelType.DINGTALK.value());
            cct.add(ChannelType.WHATSAPP.value());
            cct.add(ChannelType.WECOM.value());
            cct.add(ChannelType.WECHAT.value());
            this.controlChannelTypes = Collections.unmodifiableSet(cct);
            this.sessionMapChannelTypes = Set.of("feishu_enterprise");
            // Bind the server-push handler at construction: AppGateway never calls
            // setOutboundPipeline, so binding only there dropped every AgentServer
            // push frame (trace.updated hints, cron pushes) with
            // "no handler registered".
            if (this.agentClient != null) {
                this.agentClient.setServerPushHandler(this::handleAgentServerPush);
            }
            instance = this;
        }
    }

    /**
     * Get the singleton instance.
     *
     * <p>Mirrors Python {@code @classmethod get_instance(cls, agent_client=None)}. Returns the existing instance if
     * already created; requires {@code agentClient} if not yet created.
     *
     * @param agentClient agent server client (nullable if already initialized)
     * @return the singleton
     * @throws IllegalStateException if not yet created and {@code agentClient} is null
     * @since 0.2.0
     */
    public static MessageHandler getInstance(AgentServerClient agentClient) {
        return getInstance(agentClient, null);
    }

    /**
     * Get or create the singleton using explicit dependencies.
     *
     * @param agentClient agent server client
     * @param extensionRegistry extension registry
     * @return singleton message handler
     */
    public static MessageHandler getInstance(AgentServerClient agentClient, ExtensionRegistry extensionRegistry) {
        MessageHandler existing = instance;
        if (existing != null) {
            return existing;
        }
        if (agentClient == null) {
            throw new IllegalStateException(
                    "MessageHandler 尚未初始化，请先使用 MessageHandler(client) 或 getInstance(client) 创建");
        }
        return new MessageHandler(agentClient, extensionRegistry);
    }

    /**
     * @return the singleton, or {@code null} if not yet created
     * @since 0.2.0
     */
    public static MessageHandler getInstanceOrNull() {
        return instance;
    }

    // Pipeline setters
    /**
     * Set the inbound pipeline (digital-avatar message filter).
     *
     * @param pipeline function returning {@code true} to forward, {@code false} to drop (nullable)
     * @since 0.2.0
     */
    public void setInboundPipeline(Function<Message, CompletableFuture<Boolean>> pipeline) {
        this.inboundPipeline = pipeline;
    }

    /**
     * Trigger the Python-compatible {@code SessionStart} hook without blocking a channel connection.
     *
     * @param sessionId active session identifier
     * @param source session source or channel type
     */
    public void triggerSessionStartHook(String sessionId, String source) {
        if (gatewayHookHandler == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        async.execute(() -> gatewayHookHandler.onSessionStart(sessionId, source).join());
    }

    /**
     * Set the outbound pipeline (digital-avatar routing) and wire the AgentServer push handler.
     *
     * <p>Mirrors Python {@code set_outbound_pipeline} — also binds the server-push handler on the agent client.
     *
     * @param pipeline function applied to each outbound message before enqueue (nullable)
     * @since 0.2.0
     */
    public void setOutboundPipeline(Function<Message, CompletableFuture<Void>> pipeline) {
        this.outboundPipeline = pipeline;
        if (agentClient != null) {
            agentClient.setServerPushHandler(this::handleAgentServerPush);
        }
    }

    /**
     * Set the cron controller (used to dispatch cron push payloads from the AgentServer).
     *
     * @param controller cron controller (nullable)
     * @since 0.2.0
     */
    public void setCronController(Object controller) {
        this.cronController = controller;
    }

    /**
     * Set the channel manager (mirrors Python {@code set_channel_manager}).
     *
     * <p>Used by {@code AppGateway} to wire the channel registry so the message handler can look up
     * channels for fan-out routing and config-driven channel lifecycle control.
     *
     * @param channelManager channel manager (nullable)
     * @since 0.2.5
     */
    public void setChannelManager(
            com.openjiuwen.swarm.gateway.channel_manager.ChannelManager channelManager) {
        this.channelManager = channelManager;
    }

    /**
     * @return the channel manager (nullable)
     * @since 0.2.5
     */
    public com.openjiuwen.swarm.gateway.channel_manager.ChannelManager getChannelManager() {
        return channelManager;
    }

    /**
     * Return the {@code SessionSharingRegistry} instance for V2 shared-session routing.
     *
     * <p>Mirrors Python {@code get_session_sharing_registry}.
     *
     * @return the session sharing registry
     * @since 0.2.5
     */
    public com.openjiuwen.swarm.gateway.routing.SessionSharing.SessionSharingRegistry getSessionSharingRegistry() {
        return sessionSharing;
    }

    /**
     * @return the agent server client
     * @since 0.2.5
     */
    public AgentServerClient getAgentClient() {
        return agentClient;
    }

    /**
     * @return the join/exit handlers instance
     * @since 0.2.5
     */
    public JoinExitHandlers getJoinExit() {
        return joinExit;
    }

    /**
     * Extract session_id from a session_ref string.
     *
     * <p>Mirrors Python {@code extract_session_id_from_ref}. Supports two formats:
     * {@code team_<name>_session_<id>} → extracts {@code <id>}, or plain {@code <session_id>} → returned as-is.
     *
     * @param sessionRef session reference (nullable)
     * @return session id, or {@code null} if session_ref is blank
     * @since 0.2.5
     */
    public static String extractSessionIdFromRef(String sessionRef) {
        if (sessionRef == null || sessionRef.isEmpty()) {
            return null;
        }
        String[] parts = sessionRef.split("_session_", 2);
        if (parts.length == 2) {
            return parts[1];
        }
        return sessionRef;
    }

    /**
     * Extract team_name from a session_ref string.
     *
     * <p>Mirrors Python {@code extract_team_name_from_ref}.
     *
     * @param sessionRef session reference (nullable)
     * @return team name, or {@code "unknown"} if blank
     * @since 0.2.5
     */
    public static String extractTeamNameFromRef(String sessionRef) {
        if (sessionRef == null || sessionRef.isEmpty()) {
            return "unknown";
        }
        String prefix = sessionRef.replaceFirst("team_", "");
        return prefix.split("_session_", 2)[0];
    }

    /**
     * Resolve the effective app_id from a Message.
     *
     * <p>Mirrors Python {@code resolve_app_id}. Reads {@code msg.app_id} first (V2), falls back to
     * {@code msg.bot_id}, then {@code "default"}.
     *
     * @param msg message
     * @return app id
     * @since 0.2.5
     */
    public static String resolveAppId(Message msg) {
        String appId = msg.getAppId();
        if (appId != null && !appId.isEmpty()) {
            return appId;
        }
        String botId = msg.getBotId();
        if (botId != null && !botId.isEmpty()) {
            return botId;
        }
        return "default";
    }

    /**
     * Public wrapper for {@code sendChannelNotice} — used by {@code JoinExitHandlers}.
     *
     * @param userInfos   user info map
     * @param channelId   channel id
     * @param sessionId   session id
     * @param textOrPayload notice text or payload map
     * @return a future that completes when the notice is sent
     * @since 0.2.5
     */
    public CompletableFuture<Void> sendChannelNoticePublic(
            Map<String, Object> userInfos, String channelId, String sessionId, Object textOrPayload) {
        return sendChannelNotice(userInfos, channelId, sessionId, textOrPayload);
    }

    /**
     * Public wrapper for {@code getOrCreateChannelState} — used by {@code JoinExitHandlers}.
     *
     * @param msg message
     * @return channel control state
     * @since 0.2.5
     */
    public ChannelControlState getOrCreateChannelStatePublic(Message msg) {
        return getOrCreateChannelState(msg);
    }

    /**
     * Return the logical session id of the channel state for {@code msg}, or {@code null} if none.
     *
     * <p>Mirrors Python {@code self.get_or_create_channel_state(msg).session_id} without leaking the
     * private {@code ChannelControlState} type to callers outside the inner class.
     *
     * @param msg message
     * @return logical session id (nullable)
     * @since 0.2.5
     */
    public String getChannelStateSessionId(Message msg) {
        ChannelControlState state = getOrCreateChannelState(msg);
        return state != null ? state.sessionId : null;
    }

    // Channel entry point
    /**
     * Handle an inbound channel message (synchronously enqueued).
     *
     * <p>Mirrors Python {@code handle_message} — puts the message into {@code userMessages} via {@code putNowait}.
     *
     * @param msg inbound message
     * @since 0.2.0
     */
    public void handleMessage(Message msg) {
        Map<String, Object> metadata = msg.getMetadata() == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(msg.getMetadata());
        String userId = strOr(msg.getUserId(), "").isBlank()
                ? strOr(metadata.get("im_sender_user_id"), "") : msg.getUserId();
        String chatId = strOr(metadata.get("im_thread_id"), "");
        String[] joined = sessionSharing.resolveMemberByUser(
                msg.getChannelId(), resolveAppId(msg), userId, chatId);
        if (joined != null) {
            String memberName = joined[1];
            msg.setSessionId(joined[0]);
            metadata.put("member_name", memberName);
            msg.setMetadata(metadata);
            if (msg.getReqMethod() == ReqMethod.CHAT_SEND) {
                Map<String, Object> original = msg.getParams() == null ? Map.of() : msg.getParams();
                Map<String, Object> human = new LinkedHashMap<>(original);
                human.put("session_id", joined[0]);
                human.put("member_id", memberName);
                human.put("target_member_id", memberName);
                human.put("sender", memberName);
                String body = strOr(original.get("query"), "");
                human.put("body", body.isBlank() ? strOr(original.get("content"), "") : body);
                human.put("mode", "team");
                msg.setParams(human);
                msg.setReqMethod(ReqMethod.TEAM_HUMAN_MESSAGE);
                msg.setStream(false);
            }
        }
        userMessages.offer(msg);
        LOG.info("[MessageHandler] _user_messages enqueued: id={} channel_id={} session_id={}",
                msg.getId(), msg.getChannelId(), msg.getSessionId());
    }

    // Channel control state
    /**
     * Read the channel's default session id / mode from config.
     *
     * <p>Mirrors Python {@code _get_channel_default_state}.
     */
    private ChannelControlState getChannelDefaultState(String channelId) {
        Map<String, Object> cfg;
        try {
            cfg = com.openjiuwen.swarm.common.Config.getConfigRaw();
        } catch (Exception e) {
            cfg = Map.of();
        }
        Object channelsCfg = cfg.get("channels");
        Map<String, Object> chCfg = channelsCfg instanceof Map<?, ?> m && m.get(channelId) instanceof Map<?, ?> cm
                ? uncheckedMap(cm) : Map.of();
        String sidRaw = strOr(chCfg.get("default_session_id"), "").trim();
        String sid = sidRaw.isEmpty() ? null : sidRaw;
        if (sid == null) {
            sid = generateChannelSessionId(channelId);
        }
        String modeRaw = strOr(chCfg.get("default_mode"), "agent.plan").trim().toLowerCase(Locale.ROOT);
        Mode mode = mapModeRaw(modeRaw);
        return new ChannelControlState(sid, mode);
    }

    private static Mode mapModeRaw(String raw) {
        return switch (raw) {
            case "agent.plan" -> Mode.AGENT_PLAN;
            case "agent.fast" -> Mode.AGENT_FAST;
            case "code.plan" -> Mode.CODE_PLAN;
            case "code.normal" -> Mode.CODE_NORMAL;
            case "code.team" -> Mode.CODE_TEAM;
            case "team" -> Mode.TEAM;
            default -> Mode.AGENT_PLAN;
        };
    }

    /**
     * Build the composite channel-state key.
     *
     * <p>Mirrors Python {@code _get_channel_state_key}.
     */
    private static String getChannelStateKey(String channelId, String conversationId) {
        if (conversationId != null && !conversationId.isEmpty()) {
            return channelId + ":" + conversationId;
        }
        return channelId;
    }

    /**
     * Get-or-create the channel control state for a message.
     *
     * <p>Mirrors Python {@code _get_or_create_channel_state}.
     */
    private ChannelControlState getOrCreateChannelState(Message msg) {
        String ch = msg.getChannelId();
        String key = getChannelStateKey(ch, msg.getSessionId());
        ChannelControlState state = channelStates.get(key);
        if (state != null) {
            return state;
        }
        state = getChannelDefaultState(ch);
        String[] identity = extractIdentityTuple(msg);
        if (identity != null && channelIdMatchesSessionMapTypes(String.valueOf(ch != null ? ch : ""))) {
            state.sessionId = sessionMap.getSessionId(identity[0], identity[1], identity[2], identity[3]);
        }
        channelStates.put(key, state);
        return state;
    }

    /**
     * Generate a new channel session id.
     *
     * <p>Mirrors Python {@code _generate_channel_session_id} — {@code "{channelId}_{hexMs}_{6hex}"}.
     */
    private static String generateChannelSessionId(String channelId) {
        String ts = Long.toHexString(System.currentTimeMillis());
        byte[] rand = new byte[3];
        RNG.nextBytes(rand);
        String suffix = toHex(rand);
        return channelId + "_" + ts + "_" + suffix;
    }

    /**
     * Extract the identity tuple {@code (provider, chatId, botId, userId)} from a message.
     *
     * <p>Mirrors Python {@code _extract_identity_tuple} static method.
     */
    private static String[] extractIdentityTuple(Message msg) {
        String provider = strOr(msg.getProvider(), "").trim();
        String chatId = strOr(msg.getChatId(), "").trim();
        String botId = strOr(msg.getBotId(), "").trim();
        String userId = strOr(msg.getUserId(), "").trim();
        if (!provider.isEmpty() && !chatId.isEmpty() && !botId.isEmpty() && !userId.isEmpty()) {
            return new String[]{provider, chatId, botId, userId};
        }
        return null;
    }

    /**
     * Whether {@code channelId} matches a session-map channel family (exact or {@code base:} prefix).
     *
     * <p>Mirrors Python {@code _channel_id_matches_session_map_types}.
     */
    private boolean channelIdMatchesSessionMapTypes(String channelId) {
        String cid = strOr(channelId, "").trim();
        for (String base : sessionMapChannelTypes) {
            if (cid.equals(base) || cid.startsWith(base + ":")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Resolve the control channel type key: prefer provider, fall back to channel id.
     *
     * <p>Mirrors Python {@code _resolve_control_channel_type}.
     */
    private static String resolveControlChannelType(Message msg) {
        String provider = strOr(msg.getProvider(), "").trim();
        if (!provider.isEmpty()) {
            return provider;
        }
        return strOr(msg.getChannelId(), "");
    }

    // Notice / cancel helpers
    /**
     * Send a system notice message to a channel.
     *
     * <p>Mirrors Python {@code _send_channel_notice}. {@code textOrPayload} may be a {@link String} (wrapped as
     * {@code {content, is_complete=true}}) or a {@link Map} (passed through, with {@code is_complete=true} defaulted).
     */
    private CompletableFuture<Void> sendChannelNotice(
            Map<String, Object> userInfos, String channelId, String sessionId, Object textOrPayload) {
        Map<String, Object> payload;
        if (textOrPayload instanceof Map<?, ?> m) {
            payload = new LinkedHashMap<>(uncheckedMap(m));
            payload.putIfAbsent("is_complete", true);
        } else {
            payload = new LinkedHashMap<>();
            payload.put("content", textOrPayload);
            payload.put("is_complete", true);
        }
        Message msg = new Message(strOr(userInfos.get("id"), UUID.randomUUID().toString()),
                "event", channelId, sessionId, Map.of(), nowSec(), true);
        msg.setPayload(payload);
        msg.setEventType(EventType.CHAT_FINAL);
        msg.setMetadata(uncheckedMap(userInfos.get("meta_data")));
        return publishRobotMessages(msg);
    }

    /**
     * Cancel gateway stream tasks for a session and send a {@code CHAT_CANCEL} to the AgentServer.
     *
     * <p>Mirrors Python {@code _cancel_agent_work_for_session}. Sends the interrupt request first,
     * waits for the response, then cancels local stream tasks so the frontend receives terminal updates.
     */
    private CompletableFuture<Void> cancelAgentWorkForSession(Message msg, String oldSid) {
        return CompletableFuture.runAsync(() -> {
            clearSessionEvolutionStates(oldSid);
            List<Thread> tasksToCancel = new ArrayList<>();
            List<String> ridsCancelled = new ArrayList<>();
            for (Map.Entry<String, Thread> e : new ArrayList<>(streamTasks.entrySet())) {
                String rid = e.getKey();
                Thread task = e.getValue();
                if (!java.util.Objects.equals(streamSessions.get(rid), oldSid)) {
                    continue;
                }
                if (task.isAlive()) {
                    ridsCancelled.add(rid);
                    tasksToCancel.add(task);
                }
            }
            if (oldSid == null && ridsCancelled.isEmpty()) {
                return;
            }
            String sidForAgent = strOr(oldSid, "").trim();
            if (sidForAgent.isEmpty()) {
                cancelTasks(tasksToCancel);
                return;
            }

            Map<String, Object> cancelParams = new LinkedHashMap<>();
            cancelParams.put("intent", "cancel");
            cancelParams.put("session_id", sidForAgent);
            String cancelMode = null;
            if (msg.getParams() instanceof Map<?, ?> p && p.get("mode") != null) {
                cancelMode = strOr(p.get("mode"), null);
            } else {
                ChannelControlState state = channelStates.getOrDefault(
                        getChannelStateKey(msg.getChannelId(), msg.getSessionId()),
                        channelStates.get(msg.getChannelId()));
                if (state != null) {
                    cancelMode = state.mode.value();
                }
            }
            if (cancelMode != null) {
                cancelParams.put("mode", cancelMode);
            }
            if (msg.getParams() instanceof Map<?, ?> p2 && p2.get("trusted_dirs") != null) {
                cancelParams.put("trusted_dirs", p2.get("trusted_dirs"));
            }

            Message cancelReq = new Message(
                    "interrupt_" + Long.toHexString(System.currentTimeMillis()) + "_" + randomHex(3),
                    "req", msg.getChannelId(), sidForAgent, cancelParams, nowSec(), true);
            cancelReq.setReqMethod(ReqMethod.CHAT_CANCEL);
            cancelReq.setMetadata(msg.getMetadata());
            cancelReq.setProvider(msg.getProvider());
            cancelReq.setChatId(msg.getChatId());
            cancelReq.setUserId(msg.getUserId());
            cancelReq.setBotId(msg.getBotId());

            try {
                Message agentMsg = prepareAgentDispatchMessage(cancelReq).join();
                E2AEnvelope envInterrupt = messageToE2a(agentMsg);
                AgentResponse resp = agentClient.sendRequest(envInterrupt).join();
                cancelTasks(tasksToCancel);
                Map<String, Object> payload = resp.getPayload() instanceof Map<?, ?> pm ? uncheckedMap(pm) : Map.of();
                if ("chat.interrupt_result".equals(payload.get("event_type"))) {
                    Message out = responseToMessage(resp, sidForAgent, msg.getMetadata());
                    publishRobotMessages(out).join();
                    LOG.info("[MessageHandler] forwarded AgentServer interrupt result: request_id={} ok={}",
                            resp.getRequestId(), resp.isOk());
                    sendCancelledToolResults(msg.getChannelId(), sidForAgent, payload, msg.getMetadata()).join();
                    return;
                }
                if (resp.isOk() && Boolean.TRUE.equals(payload.get("accepted"))) {
                    sendInterruptResultNotification(msg.getId(), msg.getChannelId(), sidForAgent,
                            "cancel", "", true, null).join();
                    return;
                }
                String errorMessage = "任务终止失败";
                Object rawError = payload.get("error");
                if (rawError == null) {
                    rawError = payload.get("message");
                }
                if (rawError instanceof String s && !s.trim().isEmpty()) {
                    errorMessage = s.trim();
                } else if (!resp.isOk()) {
                    errorMessage = "任务终止失败";
                }
                sendInterruptResultNotification(msg.getId(), msg.getChannelId(), sidForAgent,
                        "cancel", errorMessage, false, null).join();
            } catch (Exception exc) {
                LOG.warn("[MessageHandler] AgentServer interrupt request failed: {}", exc.getMessage());
                cancelTasks(tasksToCancel);
                sendInterruptResultNotification(msg.getId(), msg.getChannelId(), sidForAgent,
                        "cancel", "任务终止失败: " + exc.getMessage(), false, null).join();
            }
        }, async);
    }

    private void cancelTasks(List<Thread> tasks) {
        if (tasks.isEmpty()) {
            return;
        }
        for (Thread t : tasks) {
            t.interrupt();
        }
        for (Thread t : tasks) {
            try {
                t.join();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Cancel agent sessions on TUI/WebSocket disconnect.
     *
     * <p>Mirrors Python {@code cancel_agent_sessions_on_disconnect}.
     *
     * @param sessionKeys list of {@code (channelId, sessionId)} pairs
     * @return future that completes when all sessions are cancelled
     * @since 0.2.0
     */
    public CompletableFuture<Void> cancelAgentSessionsOnDisconnect(List<String[]> sessionKeys) {
        Set<String> seen = new HashSet<>();
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (String[] key : sessionKeys) {
            String channelId = key[0];
            String sessionId = strOr(key[1], "").trim();
            if (sessionId.isEmpty() || !seen.add(sessionId)) {
                continue;
            }
            Map<String, Object> disconnectParams = new LinkedHashMap<>();
            disconnectParams.put("intent", "cancel");
            disconnectParams.put("session_id", sessionId);
            ChannelControlState disconnectState = channelStates.getOrDefault(
                    getChannelStateKey(channelId, sessionId), channelStates.get(channelId));
            if (disconnectState != null) {
                disconnectParams.put("mode", disconnectState.mode.value());
            }
            Message stub = new Message(
                    "ws_drop_" + Long.toHexString(System.currentTimeMillis()) + "_" + randomHex(4),
                    "req", channelId, sessionId, disconnectParams, nowSec(), true);
            stub.setReqMethod(ReqMethod.CHAT_CANCEL);
            stub.setStream(false);
            futures.add(cancelAgentWorkForSession(stub, sessionId).exceptionally(ex -> {
                LOG.warn("[MessageHandler] disconnect cancel failed: channel_id={} session_id={}",
                        channelId, sessionId, ex);
                return null;
            }));
        }
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
    }

    /**
     * Apply channel state to a message (session id + mode).
     *
     * <p>Mirrors Python {@code _apply_channel_state}.
     */
    private void applyChannelState(Message msg) {
        String channelType = resolveControlChannelType(msg);
        if (!controlChannelTypes.contains(channelType)) {
            return;
        }
        ChannelControlState state = getOrCreateChannelState(msg);
        String cid = strOr(msg.getChannelId(), "");
        String[] identity = extractIdentityTuple(msg);
        if (identity != null && channelIdMatchesSessionMapTypes(cid)) {
            String sid = sessionMap.getSessionId(identity[0], identity[1], identity[2], identity[3]);
            state.sessionId = sid;
            msg.setSessionId(sid);
        } else if (state.sessionId != null) {
            msg.setSessionId(state.sessionId);
        }
        if (msg.getParams() == null) {
            msg.setParams(new LinkedHashMap<>());
        }
        if (msg.getParams() instanceof Map<?, ?>) {
            msg.getParams().putIfAbsent("mode", state.mode.value());
        }
    }

    // Slash command interception
    /**
     * Handle slash-command interception on IM channels.
     *
     * <p>Mirrors Python {@code _handle_channel_control}. Returns {@code true} if the message was a
     * control command (handled, not forwarded to the agent); {@code false} to continue normal processing.
     */
    private boolean handleChannelControl(Message msg) {
        Map<String, Object> userInfos = new LinkedHashMap<>();
        userInfos.put("id", msg.getId());
        userInfos.put("meta_data", msg.getMetadata());

        String ch = msg.getChannelId();
        String channelType = resolveControlChannelType(msg);
        if (!controlChannelTypes.contains(channelType)) {
            return false;
        }

        Map<String, Object> params = msg.getParams() != null ? msg.getParams() : Map.of();
        String text = strOr(params.get("query"), strOr(params.get("content"), "")).trim();
        if (text.isEmpty()) {
            return false;
        }

        ParsedChannelControl parsed = SlashCommandParser.parseChannelControlText(text);
        if (parsed.getAction() == ParsedControlAction.NONE) {
            return false;
        }

        LOG.info("[MessageHandler] _handle_channel_control channel={} text={} action={}",
                channelType, text, parsed.getAction().value());

        if (parsed.getAction() == ParsedControlAction.SKILLS_OK) {
            async.execute(() -> skillsSlashNotice(userInfos, ch, msg.getSessionId(), msg).join());
            return true;
        }

        ChannelControlState state = getOrCreateChannelState(msg);

        // /join has claimed a team seat: reject execution-class control commands except the whitelist.
        if (!JoinExitHandlers.isAllowedWhenJoined(parsed.getAction())
                && joinExit.senderHasJoined(msg)) {
            async.execute(() -> sendChannelNotice(userInfos, ch, msg.getSessionId(),
                    "⚠️ 当前已加入 team session，不能执行该指令。请先执行 **/exit** 退出后再试。").join());
            return true;
        }

        if (parsed.getAction() == ParsedControlAction.NEW_SESSION_OK) {
            String oldSid = state.sessionId;
            String cid = strOr(msg.getChannelId(), "");
            String[] identity = extractIdentityTuple(msg);
            String newSid;
            if (identity != null && channelIdMatchesSessionMapTypes(cid)) {
                newSid = sessionMap.getSessionId(identity[0], identity[1], identity[2], identity[3], true);
            } else {
                newSid = generateChannelSessionId(channelType);
            }
            state.sessionId = newSid;
            triggerSessionStartHook(newSid, channelType);
            async.execute(() -> newSessionCancelAndNotice(
                    userInfos, ch, msg.getSessionId(), newSid, oldSid, msg).join());
            return true;
        }
        if (parsed.getAction() == ParsedControlAction.NEW_SESSION_BAD) {
            async.execute(() -> sendChannelNotice(userInfos, ch, msg.getSessionId(), "非法指令").join());
            return true;
        }

        if (parsed.getAction() == ParsedControlAction.MODE_OK) {
            String modeStr = strOr(parsed.getModeSubcommand(), "");
            if (!Set.of("agent", "code", "team", "agent.plan", "agent.fast",
                    "code.plan", "code.normal", "code.team").contains(modeStr)) {
                async.execute(() -> sendChannelNotice(userInfos, ch, msg.getSessionId(), "非法指令").join());
                return true;
            }
            Mode oldMode = state.mode;
            String oldSid = state.sessionId;
            state.mode = mapModeRaw(modeStr);
            String newLabel = state.mode.value();
            if (oldMode != state.mode) {
                async.execute(() -> modeChangeCancelAndNotice(
                        userInfos, ch, msg.getSessionId(), oldSid, newLabel, msg).join());
            } else {
                async.execute(() -> sendChannelNotice(userInfos, ch, msg.getSessionId(),
                        buildModeChangeNoticeText(newLabel)).join());
            }
            return true;
        }

        if (parsed.getAction() == ParsedControlAction.SWITCH_OK) {
            String switchStr = strOr(parsed.getSwitchSubcommand(), "");
            Mode targetMode = null;
            switch (switchStr) {
                case "plan" -> {
                    if (state.mode == Mode.AGENT_PLAN || state.mode == Mode.AGENT_FAST) {
                        targetMode = Mode.AGENT_PLAN;
                    } else if (state.mode == Mode.CODE_PLAN || state.mode == Mode.CODE_NORMAL
                            || state.mode == Mode.CODE_TEAM) {
                        targetMode = Mode.CODE_PLAN;
                    }
                }
                case "fast" -> {
                    if (state.mode == Mode.AGENT_PLAN || state.mode == Mode.AGENT_FAST) {
                        targetMode = Mode.AGENT_FAST;
                    }
                }
                case "normal" -> {
                    if (state.mode == Mode.CODE_PLAN || state.mode == Mode.CODE_NORMAL
                            || state.mode == Mode.CODE_TEAM) {
                        targetMode = Mode.CODE_NORMAL;
                    }
                }
                case "team" -> {
                    if (state.mode == Mode.CODE_PLAN || state.mode == Mode.CODE_NORMAL
                            || state.mode == Mode.CODE_TEAM) {
                        targetMode = Mode.CODE_TEAM;
                    }
                }
                default -> {
                }
            }
            if (targetMode == null) {
                async.execute(() -> sendChannelNotice(userInfos, ch, msg.getSessionId(), "非法指令").join());
                return true;
            }
            Mode oldMode = state.mode;
            String oldSid = state.sessionId;
            state.mode = targetMode;
            String newLabel = state.mode.value();
            if (oldMode != state.mode) {
                async.execute(() -> modeChangeCancelAndNotice(
                        userInfos, ch, msg.getSessionId(), oldSid, newLabel, msg).join());
            } else {
                async.execute(() -> sendChannelNotice(userInfos, ch, msg.getSessionId(),
                        buildModeChangeNoticeText(newLabel)).join());
            }
            return true;
        }

        if (parsed.getAction() == ParsedControlAction.MODE_BAD
                || parsed.getAction() == ParsedControlAction.SWITCH_BAD) {
            async.execute(() -> sendChannelNotice(userInfos, ch, msg.getSessionId(), "非法指令").join());
            return true;
        }

        if (parsed.getAction() == ParsedControlAction.BRANCH_OK) {
            final String branchName = strOr(parsed.getBranchName(), "");
            async.execute(() -> branchSlashNotice(userInfos, ch, msg.getSessionId(), msg, branchName).join());
            return true;
        }

        if (parsed.getAction() == ParsedControlAction.REWIND_OK) {
            int turnIndex = parsed.getRewindTurn() != null ? parsed.getRewindTurn() : 1;
            final int ti = turnIndex;
            async.execute(() -> rewindSlashConfirmPrompt(userInfos, ch, msg.getSessionId(), msg, ti).join());
            return true;
        }
        if (parsed.getAction() == ParsedControlAction.REWIND_CONFIRM) {
            int turnIndex = parsed.getRewindTurn() != null ? parsed.getRewindTurn() : 1;
            final int ti = turnIndex;
            async.execute(() -> rewindSlashNotice(userInfos, ch, msg.getSessionId(), msg, ti).join());
            return true;
        }
        if (parsed.getAction() == ParsedControlAction.REWIND_CANCEL) {
            async.execute(() -> sendChannelNotice(userInfos, ch, msg.getSessionId(),
                    "[收到 /rewind cancel] 已取消回退操作。").join());
            return true;
        }
        if (parsed.getAction() == ParsedControlAction.REWIND_BAD) {
            async.execute(() -> sendChannelNotice(userInfos, ch, msg.getSessionId(),
                    "非法指令，/rewind 须带正整数轮次编号，如 /rewind 2").join());
            return true;
        }

        // ── /review bad ──
        if (parsed.getAction() == ParsedControlAction.REVIEW_BAD) {
            async.execute(() -> sendChannelNotice(userInfos, ch, msg.getSessionId(),
                    "非法指令，/review 参数过长或含有非法控制字符").join());
            return true;
        }

        // ── /security-review bad ──
        if (parsed.getAction() == ParsedControlAction.SECURITY_REVIEW_BAD) {
            async.execute(() -> sendChannelNotice(userInfos, ch, msg.getSessionId(),
                    "非法指令，/security-review 参数过长或含有非法控制字符").join());
            return true;
        }

        // ── V2: /join /exit shared-session commands ──
        if (parsed.getAction() == ParsedControlAction.JOIN_OK) {
            async.execute(() -> joinExit.joinSlashHandler(userInfos, ch, msg, parsed).join());
            return true;
        }
        if (parsed.getAction() == ParsedControlAction.JOIN_BAD) {
            async.execute(() -> sendChannelNotice(userInfos, ch, msg.getSessionId(),
                    "⚠️ join 指令格式错误").join());
            return true;
        }
        if (parsed.getAction() == ParsedControlAction.EXIT_OK) {
            async.execute(() -> joinExit.exitSlashHandler(userInfos, ch, msg, parsed).join());
            return true;
        }
        if (parsed.getAction() == ParsedControlAction.EXIT_BAD) {
            async.execute(() -> sendChannelNotice(userInfos, ch, msg.getSessionId(),
                    "exit 指令格式错误。正确格式：/exit <session_id>").join());
            return true;
        }

        // ── /review [args]: inject review prompt, forward to Agent ──
        if (parsed.getAction() == ParsedControlAction.REVIEW_OK) {
            String prArg = strOr(parsed.getPrArg(), "");
            String reviewPrompt = Prompts.buildReviewPrompt(prArg);
            if (msg.getParams() == null) {
                msg.setParams(new LinkedHashMap<>());
            }
            msg.getParams().put("query", reviewPrompt);
            LOG.info("[MessageHandler] /review prompt injected channel={} pr_arg={}",
                    channelType, prArg.isEmpty() ? "<none>" : prArg);
            return false;  // continue forwarding to AgentServer
        }

        // ── /security-review [args]: pre-execute git commands, inject prompt ──
        if (parsed.getAction() == ParsedControlAction.SECURITY_REVIEW_OK) {
            String extraArg = strOr(parsed.getSecurityReviewArg(), "");
            String cwd = null;
            if (msg.getMetadata() instanceof Map<?, ?> mm) {
                Object cwdObj = mm.get("cwd");
                if (cwdObj != null) {
                    cwd = String.valueOf(cwdObj);
                }
            }
            final String fExtraArg = extraArg;
            final String fCwd = cwd;
            try {
                String securityPrompt = CompletableFuture.supplyAsync(
                        () -> Prompts.buildSecurityReviewPrompt(fExtraArg, fCwd), async).join();
                if (msg.getParams() == null) {
                    msg.setParams(new LinkedHashMap<>());
                }
                msg.getParams().put("query", securityPrompt);
                LOG.info("[MessageHandler] /security-review prompt injected channel={} extra_arg={}",
                        channelType, extraArg.isEmpty() ? "<none>" : extraArg);
                return false;  // continue forwarding to AgentServer
            } catch (Prompts.GitPreExecError exc) {
                async.execute(() -> sendChannelNotice(userInfos, ch, msg.getSessionId(),
                        "/security-review 无法执行：" + exc.getMessage()).join());
                return true;
            }
        }

        return false;
    }

    /**
     * Skills-list slash notice: send {@code skills.list} and forward the result.
     *
     * <p>Mirrors Python {@code _skills_slash_notice}.
     */
    private CompletableFuture<Void> skillsSlashNotice(
            Map<String, Object> userInfos, String channelId, String replySessionId, Message msg) {
        return CompletableFuture.runAsync(() -> {
            String reqId = "skills_slash_" + Long.toHexString(System.currentTimeMillis()) + "_" + randomHex(3);
            Message skillsReq = new Message(reqId, "req", msg.getChannelId(), msg.getSessionId(),
                    Map.of(), nowSec(), true);
            skillsReq.setReqMethod(ReqMethod.SKILLS_LIST);
            skillsReq.setStream(false);
            skillsReq.setMetadata(msg.getMetadata());
            skillsReq.setProvider(msg.getProvider());
            skillsReq.setChatId(msg.getChatId());
            skillsReq.setUserId(msg.getUserId());
            skillsReq.setBotId(msg.getBotId());
            try {
                E2AEnvelope env = messageToE2a(skillsReq);
                AgentResponse resp = agentClient.sendRequest(env).join();
                Map<String, Object> noticePayload;
                if (resp.isOk()) {
                    if (resp.getPayload() instanceof Map<?, ?>) {
                        noticePayload = new LinkedHashMap<>(uncheckedMap(resp.getPayload()));
                    } else {
                        noticePayload = new LinkedHashMap<>();
                        noticePayload.put("data", resp.getPayload());
                    }
                } else {
                    String err = "";
                    if (resp.getPayload() instanceof Map<?, ?> pm) {
                        err = strOr(pm.get("error"), "").trim();
                    }
                    noticePayload = new LinkedHashMap<>();
                    noticePayload.put("error", "获取技能列表失败" + (!err.isEmpty() ? ": " + err : ""));
                }
                sendChannelNotice(userInfos, channelId, replySessionId, noticePayload).join();
            } catch (Exception exc) {
                LOG.warn("[MessageHandler] /skills list request failed: {}", exc.getMessage());
                Map<String, Object> errPayload = new LinkedHashMap<>();
                errPayload.put("error", "获取技能列表失败：" + exc.getMessage());
                sendChannelNotice(userInfos, channelId, replySessionId, errPayload).join();
            }
        }, async);
    }

    /**
     * Branch slash notice: fork the current session.
     *
     * <p>Mirrors Python {@code _branch_slash_notice}. Sends {@code session.fork} to the AgentServer,
     * switches the channel state to the fork id, cancels old work, and notifies.
     */
    private CompletableFuture<Void> branchSlashNotice(
            Map<String, Object> userInfos, String channelId, String replySessionId, Message msg,
            String branchName) {
        return CompletableFuture.runAsync(() -> {
            ChannelControlState state = getOrCreateChannelState(msg);
            String sourceSid = state.sessionId;
            if (sourceSid == null || sourceSid.isEmpty()) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("error", "当前无活跃会话，无法分叉");
                sendChannelNotice(userInfos, channelId, replySessionId, err).join();
                return;
            }
            String channelType = resolveControlChannelType(msg);
            String newSid = generateChannelSessionId(channelType);
            try {
                Map<String, Object> forkParams = new LinkedHashMap<>();
                forkParams.put("source_session_id", sourceSid);
                forkParams.put("target_session_id", newSid);
                forkParams.put("title", branchName);
                E2AEnvelope env = GatewayNormalize.e2aFromAgentFields(
                        "branch-" + Long.toHexString(System.currentTimeMillis()) + "-" + randomHex(3),
                        channelType, sourceSid, ReqMethod.SESSION_FORK, forkParams, false, nowSec(), null);
                AgentResponse resp = agentClient.sendRequest(env).join();
                if (!resp.isOk()) {
                    Map<String, Object> pm = resp.getPayload() instanceof Map<?, ?> ? uncheckedMap(resp.getPayload())
                            : Map.of();
                    throw new IllegalArgumentException(strOr(pm.get("error"), "session.fork failed"));
                }
                Map<String, Object> result = resp.getPayload() instanceof Map<?, ?> ? uncheckedMap(resp.getPayload())
                        : Map.of();
                String forkSid = strOr(result.get("session_id"), newSid);
                String forkTitle = strOr(result.get("title"), branchName.isEmpty() ? "Branched conversation" : branchName);
                String oldSid = state.sessionId;
                state.sessionId = forkSid;
                cancelAgentWorkForSession(msg, oldSid).join();
                sendChannelNotice(userInfos, channelId, replySessionId,
                        "[收到 /branch 指令] 已分叉会话「" + forkTitle + "」，当前已切换到新会话。").join();
                LOG.info("[MessageHandler] /branch completed: source={} fork={} title={}", sourceSid, forkSid, forkTitle);
            } catch (IllegalArgumentException e) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("error", "分叉失败：" + e.getMessage());
                sendChannelNotice(userInfos, channelId, replySessionId, err).join();
            } catch (Exception exc) {
                LOG.warn("[MessageHandler] /branch failed: {}", exc.getMessage());
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("error", "分叉失败：" + exc.getMessage());
                sendChannelNotice(userInfos, channelId, replySessionId, err).join();
            }
        }, async);
    }

    /**
     * Rewind confirm prompt (step 1 of two-step rewind).
     *
     * <p>Mirrors Python {@code _rewind_slash_confirm_prompt}.
     */
    private CompletableFuture<Void> rewindSlashConfirmPrompt(
            Map<String, Object> userInfos, String channelId, String replySessionId, Message msg, int turnIndex) {
        return CompletableFuture.runAsync(() -> {
            ChannelControlState state = getOrCreateChannelState(msg);
            String targetSid = state.sessionId;
            if (targetSid == null || targetSid.isEmpty()) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("error", "当前无活跃会话，无法回退");
                sendChannelNotice(userInfos, channelId, replySessionId, err).join();
                return;
            }
            sendChannelNotice(userInfos, channelId, replySessionId,
                    "[收到 /rewind " + turnIndex + " 指令] 确认要回退到第 " + turnIndex + " 轮吗？\n"
                            + "此操作不可逆，将删除第 " + turnIndex + " 轮及之后的所有对话。\n"
                            + "请回复 /rewind confirm " + turnIndex + " 确认，或 /rewind cancel 取消。\n"
                            + "注意：回退不影响手动编辑的文件或通过 bash 执行的命令。").join();
        }, async);
    }

    /**
     * Rewind slash notice: execute the rewind and notify.
     *
     * <p>The rewind operation is dispatched through {@link SessionOpsService} when available.
     */
    private CompletableFuture<Void> rewindSlashNotice(
            Map<String, Object> userInfos, String channelId, String replySessionId, Message msg, int turnIndex) {
        return CompletableFuture.runAsync(() -> {
            ChannelControlState state = getOrCreateChannelState(msg);
            String targetSid = state.sessionId;
            if (targetSid == null || targetSid.isEmpty()) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("error", "当前无活跃会话，无法回退");
                sendChannelNotice(userInfos, channelId, replySessionId, err).join();
                return;
            }
            try {
                cancelAgentWorkForSession(msg, targetSid).join();
                SessionOpsService sessionOps = lookupSessionOpsService();
                if (sessionOps == null) {
                    Map<String, Object> err = new LinkedHashMap<>();
                    err.put("error", "回退失败：session ops service 未注入");
                    sendChannelNotice(userInfos, channelId, replySessionId, err).join();
                    return;
                }
                Map<String, Object> result = sessionOps.rewindSession(targetSid, turnIndex);
                String preview = strOr(result.get("content_preview"), "");
                Object remainingObj = result.get("remaining_records");
                Object removedObj = result.get("removed_records");
                int remaining = remainingObj instanceof Number n ? n.intValue() : 0;
                int removed = removedObj instanceof Number n2 ? n2.intValue() : 0;
                String previewShort = preview.length() > 50 ? preview.substring(0, 50) : preview;
                sendChannelNotice(userInfos, channelId, replySessionId,
                        "[收到 /rewind 指令] 已回退到第 " + turnIndex + " 轮"
                                + "（\"" + previewShort + "\"）"
                                + "，删除 " + removed + " 条记录，剩余 " + remaining + " 条。").join();
                LOG.info("[MessageHandler] /rewind completed: session={} turn={} remaining={} removed={}",
                        targetSid, turnIndex, remaining, removed);
            } catch (IllegalArgumentException e) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("error", "回退失败：" + e.getMessage());
                sendChannelNotice(userInfos, channelId, replySessionId, err).join();
            } catch (Exception exc) {
                LOG.warn("[MessageHandler] /rewind failed: {}", exc.getMessage());
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("error", "回退失败：" + exc.getMessage());
                sendChannelNotice(userInfos, channelId, replySessionId, err).join();
            }
        }, async);
    }

    /**
     * Look up the {@link SessionOpsService} from the extension registry (nullable).
     *
     * <p>A concrete service may be supplied through dependency injection.
     */
    private SessionOpsService lookupSessionOpsService() {
        return null;
    }

    private CompletableFuture<Void> newSessionCancelAndNotice(
            Map<String, Object> userInfos, String channelId, String replySessionId,
            String newSid, String oldSid, Message msg) {
        return cancelAgentWorkForSession(msg, oldSid)
                .thenCompose(v -> sendChannelNotice(userInfos, channelId, replySessionId,
                        "[收到 CLI 指令], session_id 已变更为 " + newSid));
    }

    private CompletableFuture<Void> modeChangeCancelAndNotice(
            Map<String, Object> userInfos, String channelId, String replySessionId,
            String oldSid, String newModeLabel, Message msg) {
        return cancelAgentWorkForSession(msg, oldSid)
                .thenCompose(v -> sendChannelNotice(userInfos, channelId, replySessionId,
                        buildModeChangeNoticeText(newModeLabel)));
    }

    private static String buildModeChangeNoticeText(String modeLabel) {
        return "[收到 CLI 指令], mode 已变更为 " + modeLabel;
    }

    // Queue accessors
    /**
     * Publish a message to the user queue (async).
     *
     * @since 0.2.0
     */
    public CompletableFuture<Void> publishUserMessages(Message msg) {
        return CompletableFuture.runAsync(() -> {
            try {
                userMessages.put(msg);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, async);
    }

    /**
     * Publish a message to the user queue (non-blocking).
     *
     * @since 0.2.0
     */
    public void publishUserMessagesNowait(Message msg) {
        userMessages.offer(msg);
    }

    /**
     * Consume a message from the user queue.
     *
     * <p>Mirrors Python {@code consume_user_messages}. {@code timeout <= 0} returns immediately or null;
     * {@code timeout > 0} waits up to that duration; blocking when the caller uses {@link #consumeUserMessagesBlocking()}.
     *
     * @param timeout timeout (≤ 0 → non-blocking)
     * @param unit unit
     * @return the next message, or {@code null} on timeout/empty
     * @since 0.2.0
     */
    public Message consumeUserMessages(long timeout, TimeUnit unit) {
        if (timeout <= 0) {
            return userMessages.poll();
        }
        try {
            return userMessages.poll(timeout, unit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * Blocking consume from the user queue (timeout = None in Python).
     *
     * @return the next message
     * @since 0.2.0
     */
    public Message consumeUserMessagesBlocking() {
        try {
            return userMessages.take();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * Publish an outbound robot message.
     *
     * <p>Mirrors Python {@code publish_robot_messages} — runs the outbound pipeline (if set) before enqueuing.
     *
     * @param msg outbound message
     * @return future that completes when the message is enqueued
     * @since 0.2.0
     */
    public CompletableFuture<Void> publishRobotMessages(Message msg) {
        if (outboundPipeline != null) {
            return outboundPipeline.apply(msg).exceptionally(ex -> {
                LOG.warn("Outbound pipeline error, message queued without routing", ex);
                return null;
            }).thenRun(() -> robotMessages.offer(msg));
        }
        robotMessages.offer(msg);
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Publish an outbound robot message (non-blocking).
     *
     * @since 0.2.0
     */
    public void publishRobotMessagesNowait(Message msg) {
        robotMessages.offer(msg);
    }

    /**
     * Poll for an outbound robot message, waiting up to the given timeout.
     *
     * <p>Mirrors Python {@code consume_robot_messages(timeout=1.0)}. Returns {@code null} on timeout.
     *
     * @param timeout timeout
     * @param unit unit
     * @return the next robot message, or {@code null} on timeout
     * @since 0.2.0
     */
    public Message consumeRobotMessages(long timeout, TimeUnit unit) {
        if (timeout <= 0) {
            return robotMessages.poll();
        }
        try {
            return robotMessages.poll(timeout, unit);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    // ACP session aliasing
    /**
     * Whether a session id is in the SessionMap style ({@code provider::chatId::botId[::userId]::ts::suffix}).
     *
     * <p>Mirrors Python {@code _is_session_map_style_session_id}.
     */
    private static boolean isSessionMapStyleSessionId(String sessionId) {
        String s = strOr(sessionId, "");
        String[] parts = s.split("::");
        if (parts.length != 5 && parts.length != 6) {
            return false;
        }
        for (String p : parts) {
            if (p == null || p.trim().isEmpty()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether a session id is a known jiuwenclaw-style id (prefix or session-map style).
     *
     * <p>Mirrors Python {@code _is_known_jiuwenclaw_session_id}.
     */
    private static boolean isKnownJiuwenclawSessionId(String sessionId) {
        String sid = strOr(sessionId, "").trim();
        if (sid.isEmpty()) {
            return false;
        }
        for (String prefix : KNOWN_JIUWENCLAW_SESSION_PREFIXES) {
            if (sid.startsWith(prefix)) {
                return true;
            }
        }
        return isSessionMapStyleSessionId(sid);
    }

    /**
     * Ensure the ACP agent session exists via a {@code session.create} request.
     *
     * <p>Mirrors Python {@code _ensure_acp_agent_session}.
     */
    private CompletableFuture<String> ensureAcpAgentSession(String sessionId) {
        return CompletableFuture.supplyAsync(() -> {
            E2AEnvelope env = GatewayNormalize.e2aFromAgentFields(
                    "acp-session-create-" + Long.toHexString(System.currentTimeMillis()) + "-" + randomHex(3),
                    ACP_CHANNEL_ID, sessionId, ReqMethod.SESSION_CREATE,
                    Map.of("session_id", sessionId), false, nowSec(), null);
            AgentResponse resp = agentClient.sendRequest(env).join();
            if (!resp.isOk()) {
                Map<String, Object> pm = resp.getPayload() instanceof Map<?, ?> ? uncheckedMap(resp.getPayload())
                        : Map.of();
                throw new SwarmException(strOr(pm.get("error"), "acp session.create failed"));
            }
            Map<String, Object> pm = resp.getPayload() instanceof Map<?, ?> ? uncheckedMap(resp.getPayload())
                    : Map.of();
            String resolved = strOr(firstNonNull(pm.get("sessionId"), pm.get("session_id")), sessionId).trim();
            if (resolved.isEmpty()) {
                throw new SwarmException("acp session.create returned empty session_id");
            }
            return resolved;
        }, async);
    }

    /**
     * Resolve an external ACP session id to an internal one (double-checked-locked alias).
     *
     * <p>Mirrors Python {@code _resolve_acp_internal_session_id}. Returns a
     * {@code (internalId, aliased)} pair.
     */
    private CompletableFuture<String[]> resolveAcpInternalSessionId(String externalSessionId) {
        String external = strOr(externalSessionId, "").trim();
        if (external.isEmpty()) {
            return CompletableFuture.completedFuture(new String[]{null, "false"});
        }
        String cached = acpSessionAliases.get(external);
        if (cached != null) {
            return CompletableFuture.completedFuture(new String[]{cached, String.valueOf(!cached.equals(external))});
        }
        acpSessionAliasLock.lock();
        try {
            cached = acpSessionAliases.get(external);
            if (cached != null) {
                return CompletableFuture.completedFuture(
                        new String[]{cached, String.valueOf(!cached.equals(external))});
            }
            String desired = isKnownJiuwenclawSessionId(external) ? external : generateChannelSessionId(ACP_CHANNEL_ID);
            return ensureAcpAgentSession(desired).thenApply(ensured -> {
                acpSessionAliases.put(external, ensured);
                return new String[]{ensured, String.valueOf(!ensured.equals(external))};
            });
        } finally {
            acpSessionAliasLock.unlock();
        }
    }

    /**
     * Prepare a message for agent dispatch, resolving ACP session aliases.
     *
     * <p>Mirrors Python {@code _prepare_agent_dispatch_message}.
     */
    private CompletableFuture<Message> prepareAgentDispatchMessage(Message msg) {
        if (!ACP_CHANNEL_ID.equals(msg.getChannelId())) {
            return CompletableFuture.completedFuture(msg);
        }
        if (msg.getReqMethod() == ReqMethod.INITIALIZE || msg.getReqMethod() == ReqMethod.SESSION_CREATE) {
            return CompletableFuture.completedFuture(msg);
        }
        return resolveAcpInternalSessionId(msg.getSessionId()).thenCompose(pair -> {
            String internalSessionId = pair[0];
            boolean aliased = "true".equals(pair[1]);
            if (internalSessionId == null) {
                return CompletableFuture.completedFuture(msg);
            }
            Map<String, Object> params = new LinkedHashMap<>(msg.getParams() != null ? msg.getParams() : Map.of());
            params.put("session_id", internalSessionId);
            Map<String, Object> metadata = new LinkedHashMap<>(msg.getMetadata() != null ? msg.getMetadata() : Map.of());
            if (aliased) {
                metadata.putIfAbsent(ACP_ORIGINAL_SESSION_ID_KEY, strOr(msg.getSessionId(), ""));
            }
            Message out = new Message(msg.getId(), msg.getType(), msg.getChannelId(), internalSessionId,
                    params, msg.getTimestamp(), msg.isOk());
            copyMessageFields(out, msg);
            out.setMetadata(metadata.isEmpty() ? null : metadata);
            return CompletableFuture.completedFuture(out);
        });
    }

    /**
     * Reverse-lookup the external ACP session id from an internal one.
     *
     * <p>Mirrors Python {@code _resolve_acp_external_session_id}.
     */
    private String resolveAcpExternalSessionId(String sessionId, Map<String, Object> metadata) {
        String sid = strOr(sessionId, "").trim();
        if (sid.isEmpty()) {
            return null;
        }
        if (metadata != null) {
            String original = strOr(metadata.get(ACP_ORIGINAL_SESSION_ID_KEY), "").trim();
            if (!original.isEmpty()) {
                return original;
            }
        }
        for (Map.Entry<String, String> e : acpSessionAliases.entrySet()) {
            if (sid.equals(e.getValue())) {
                return e.getKey();
            }
        }
        return sid;
    }

    // @file / attachment resolution
    private static final Pattern AT_FILE_PATTERN = Pattern.compile(
            "(?:(?<=\\s)|^)@(?:\"([^\"]+)\"|([^\\s#]+))(?:#[^#\\s]*)?");

    /**
     * Inline {@code @path} file references in content.
     *
     * <p>Mirrors Python {@code _resolve_at_file_references}.
     */
    static String resolveAtFileReferences(String content, String cwd, Integer maxFileSize) {
        if (content == null || content.isEmpty()) {
            return content;
        }
        String workingDir = cwd != null ? cwd : System.getProperty("user.dir");
        int limit = maxFileSize != null ? maxFileSize : DEFAULT_INLINE_FILE_SIZE_LIMIT;
        Matcher m = AT_FILE_PATTERN.matcher(content);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String raw = m.group(1) != null ? m.group(1) : m.group(2);
            if (raw == null || raw.isEmpty()) {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
                continue;
            }
            String resolved = resolveReferencePath(raw, workingDir);
            try {
                Path path = FileSystems.getDefault().getPath(resolved);
                if (!Files.isRegularFile(path)) {
                    m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
                    continue;
                }
                long size = Files.size(path);
                boolean truncated = false;
                String text;
                if (maxFileSize == null) {
                    text = Files.readString(path, StandardCharsets.UTF_8);
                } else {
                    byte[] bytes = Files.readAllBytes(path);
                    if (bytes.length > limit) {
                        truncated = true;
                        text = new String(bytes, 0, limit, StandardCharsets.UTF_8);
                    } else {
                        text = new String(bytes, StandardCharsets.UTF_8);
                    }
                }
                if (truncated) {
                    text = text + "\n... (truncated, original_size=" + size + " bytes)";
                }
                m.appendReplacement(sb, Matcher.quoteReplacement(
                        "\n<file-content path=\"" + raw + "\">\n" + text + "\n</file-content>\n"));
            } catch (java.io.IOException | RuntimeException e) {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
            }
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * Whether a raw path is absolute.
     *
     * <p>Mirrors Python {@code _is_absolute_reference_path}.
     */
    private static boolean isAbsoluteReferencePath(String raw) {
        return raw.startsWith("/") || (raw.length() >= 3 && raw.charAt(1) == ':' && raw.charAt(2) == '\\');
    }

    /**
     * Resolve a raw path against cwd.
     *
     * <p>Mirrors Python {@code _resolve_reference_path}.
     */
    private static String resolveReferencePath(String raw, String cwd) {
        String workingDir = cwd != null ? cwd : System.getProperty("user.dir");
        if (raw.startsWith("~/")) {
            return Path.of(System.getProperty("user.home"), raw.substring(2)).toString();
        }
        if (isAbsoluteReferencePath(raw)) {
            return raw;
        }
        return Path.of(workingDir, raw).toString();
    }

    /**
     * Normalize structured attachments (dedup by resolved path).
     *
     * <p>Mirrors Python {@code _normalize_structured_attachments}.
     */
    private static List<Map<String, Object>> normalizeStructuredAttachments(Object attachments, String cwd) {
        if (!(attachments instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> normalized = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> im)) {
                continue;
            }
            String rawPath = strOr(im.get("path"), "").trim();
            if (rawPath.isEmpty()) {
                continue;
            }
            String resolvedPath = resolveReferencePath(rawPath, cwd);
            if (!seen.add(resolvedPath)) {
                continue;
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("path", resolvedPath);
            entry.put("type", strOr(im.get("type"), "file").trim().isEmpty() ? "file"
                    : strOr(im.get("type"), "file").trim());
            entry.put("filename", strOr(im.get("filename"),
                    Path.of(resolvedPath).getFileName().toString()).trim());
            normalized.add(entry);
        }
        return normalized;
    }

    /**
     * Strip {@code @} prefix from content mentions that correspond to structured attachments.
     *
     * <p>Mirrors Python {@code _strip_attached_mentions}.
     */
    private static String stripAttachedMentions(String content, List<Map<String, Object>> attachments, String cwd) {
        if (content == null || content.isEmpty() || attachments == null || attachments.isEmpty()) {
            return content;
        }
        Set<String> attachedPaths = new HashSet<>();
        for (Map<String, Object> item : attachments) {
            String p = strOr(item.get("path"), "").trim();
            if (!p.isEmpty()) {
                attachedPaths.add(resolveReferencePath(p, cwd));
            }
        }
        if (attachedPaths.isEmpty()) {
            return content;
        }
        Matcher m = AT_FILE_PATTERN.matcher(content);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String raw = m.group(1) != null ? m.group(1) : m.group(2);
            if (raw == null || raw.isEmpty()) {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
                continue;
            }
            String resolved = resolveReferencePath(raw, cwd);
            if (!attachedPaths.contains(resolved)) {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
                continue;
            }
            String prefix = m.group(0).startsWith("@") && (m.start() == 0 || Character.isWhitespace(
                    content.charAt(m.start() - 1))) ? "" : "";
            m.appendReplacement(sb, Matcher.quoteReplacement(prefix + raw));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * Merge normalized attachments as {@code @"path"} prefix and inline.
     *
     * <p>Mirrors Python {@code _resolve_structured_attachments}.
     */
    private static String resolveStructuredAttachments(String content, Object attachments, String cwd) {
        List<Map<String, Object>> normalized = normalizeStructuredAttachments(attachments, cwd);
        if (normalized.isEmpty()) {
            return content;
        }
        StringBuilder prefix = new StringBuilder();
        for (Map<String, Object> item : normalized) {
            if (prefix.length() > 0) {
                prefix.append(' ');
            }
            prefix.append("@\"").append(item.get("path")).append("\"");
        }
        String cleaned = stripAttachedMentions(content, normalized, cwd);
        String merged = (prefix + " " + cleaned).trim();
        return resolveAtFileReferences(merged, cwd, DEFAULT_INLINE_FILE_SIZE_LIMIT);
    }

    // Message conversion
    /**
     * Convert a {@link Message} to an {@link E2AEnvelope}.
     *
     * <p>Mirrors Python {@code message_to_e2a} — delegates to {@link GatewayNormalize#messageToE2aOrFallback}.
     */
    public static E2AEnvelope messageToE2a(Message msg) {
        return GatewayNormalize.messageToE2aOrFallback(msg);
    }

    /**
     * Merge request-then-response metadata (response wins).
     *
     * <p>Mirrors Python {@code _merge_agent_metadata}. Returns {@code null} if both empty.
     */
    private static Map<String, Object> mergeAgentMetadata(
            Map<String, Object> requestMetadata, Map<String, Object> responseMetadata) {
        Map<String, Object> reqMd = requestMetadata != null ? requestMetadata : Map.of();
        Map<String, Object> respMd = responseMetadata != null ? responseMetadata : Map.of();
        if (reqMd.isEmpty() && respMd.isEmpty()) {
            return null;
        }
        Map<String, Object> merged = new LinkedHashMap<>(reqMd);
        merged.putAll(respMd);
        return merged;
    }

    /**
     * Convert a non-stream {@link AgentResponse} to a {@link Message}.
     *
     * <p>Mirrors Python {@code _response_to_message}.
     */
    static Message responseToMessage(AgentResponse resp, String sessionId, Map<String, Object> requestMetadata) {
        Map<String, Object> metadata = mergeAgentMetadata(requestMetadata, resp.getMetadata());
        boolean groupDigitalAvatar = metadata != null && boolOr(metadata.get("group_digital_avatar"), false);
        boolean enableMemory = metadata == null || boolOr(metadata.get("enable_memory"), true);

        if (resp.getPayload() instanceof Map<?, ?> pm) {
            Object etObj = pm.get("event_type");
            if (etObj instanceof String etStr) {
                EventType eventType = EventType.fromRaw(etStr);
                if (eventType != null) {
                    Message msg = new Message(resp.getRequestId(), "event", resp.getChannelId(), sessionId,
                            Map.of(), nowSec(), true);
                    msg.setPayload(uncheckedMap(resp.getPayload()));
                    msg.setEventType(eventType);
                    msg.setMetadata(metadata);
                    msg.setGroupDigitalAvatar(groupDigitalAvatar);
                    msg.setEnableMemory(enableMemory);
                    return msg;
                }
            }
        }
        Message msg = new Message(resp.getRequestId(), "res", resp.getChannelId(), sessionId,
                Map.of(), nowSec(), resp.isOk());
        msg.setPayload(resp.getPayload() instanceof Map<?, ?> ? uncheckedMap(resp.getPayload()) : null);
        msg.setEventType(EventType.CHAT_FINAL);
        msg.setMetadata(metadata);
        msg.setGroupDigitalAvatar(groupDigitalAvatar);
        msg.setEnableMemory(enableMemory);
        return msg;
    }

    /**
     * Convert a stream {@link AgentResponseChunk} to a {@link Message}.
     *
     * <p>Mirrors Python {@code _chunk_to_message}.
     */
    static Message chunkToMessage(AgentResponseChunk chunk, String sessionId, Map<String, Object> metadata) {
        boolean groupDigitalAvatar = metadata != null && boolOr(metadata.get("group_digital_avatar"), false);
        boolean enableMemory = metadata == null || boolOr(metadata.get("enable_memory"), true);
        EventType eventType = null;
        if (chunk.getPayload() instanceof Map<?, ?> pm) {
            Object etObj = pm.get("event_type");
            if (etObj instanceof String etStr) {
                eventType = EventType.fromRaw(etStr);
                if (eventType == null) {
                    LOG.debug("unknown event_type: {}", etStr);
                }
            }
        }
        Message msg = new Message(chunk.getRequestId(), "event", chunk.getChannelId(), sessionId,
                Map.of(), nowSec(), true);
        msg.setPayload(chunk.getPayload() instanceof Map<?, ?> ? uncheckedMap(chunk.getPayload()) : null);
        msg.setEventType(eventType);
        msg.setMetadata(metadata);
        msg.setGroupDigitalAvatar(groupDigitalAvatar);
        msg.setEnableMemory(enableMemory);
        return msg;
    }

    // AgentServer push / cron
    /**
     * AgentServer {@code send_push} downlink handler.
     *
     * <p>Mirrors Python {@code _handle_agent_server_push}. Parses the wire chunk, resolves the
     * session id, merges metadata, routes cron responses, drops terminal chunks, tracks evolution state, converts
     * and publishes.
     */
    private CompletableFuture<Void> handleAgentServerPush(Map<String, Object> wire) {
        return CompletableFuture.runAsync(() -> {
            AgentResponseChunk chunk;
            try {
                chunk = WireCodec.parseAgentServerWireChunk(wire);
            } catch (Exception e) {
                LOG.warn("[MessageHandler] server_push parse failed: {}", e.getMessage());
                return;
            }
            String rid = strOr(chunk.getRequestId(), "");
            Object sidRaw = wire.get("session_id");
            String sessionId;
            if (sidRaw != null && !strOr(sidRaw, "").trim().isEmpty()) {
                sessionId = strOr(sidRaw, "");
            } else {
                sessionId = streamSessions.get(rid);
            }
            Map<String, Object> requestMetadata = streamMetadata.get(rid);
            Object wmd = wire.get("metadata");
            Map<String, Object> respMd;
            if (wmd instanceof Map<?, ?> wm) {
                respMd = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : wm.entrySet()) {
                    if (!E2AConstants.E2A_WIRE_INTERNAL_METADATA_KEYS.contains(e.getKey())) {
                        respMd.put(String.valueOf(e.getKey()), e.getValue());
                    }
                }
            } else {
                respMd = null;
            }
            Map<String, Object> busMetadata = mergeAgentMetadata(requestMetadata, respMd);
            if (ACP_CHANNEL_ID.equals(chunk.getChannelId())) {
                sessionId = resolveAcpExternalSessionId(sessionId, busMetadata);
            }
            if (chunk.getPayload() instanceof Map<?, ?> pm
                    && "cron.response".equals(pm.get("event_type"))) {
                handleCronPushPayload(uncheckedMap(chunk.getPayload()), rid, chunk.getChannelId(),
                        sessionId, busMetadata).join();
                return;
            }
            if (isTerminalStreamChunk(chunk)) {
                LOG.debug("[MessageHandler] ignoring server_push terminal chunk: request_id={}", chunk.getRequestId());
                return;
            }
            handleEvolutionChunk(chunk, sessionId, busMetadata).join();
            Message out = chunkToMessage(chunk, sessionId, busMetadata);
            publishRobotMessages(out).join();
            LOG.info("[MessageHandler] server_push written to robot_messages: request_id={} channel_id={}",
                    rid, chunk.getChannelId());
        }, async);
    }

    /**
     * Dispatch a cron push payload to the cron controller.
     *
     * <p>Mirrors Python {@code _handle_cron_push_payload}.
     */
    @SuppressWarnings("unchecked")
    private CompletableFuture<Void> handleCronPushPayload(
            Map<String, Object> payload, String requestId, String channelId,
            String sessionId, Map<String, Object> metadata) {
        Object cc = cronController;
        if (cc == null) {
            return CompletableFuture.completedFuture(null);
        }
        return CompletableFuture.runAsync(() -> {
            String action = strOr(payload.get("action"), "").trim();
            Object paramsObj = payload.get("data");
            Map<String, Object> params = paramsObj instanceof Map<?, ?> ? uncheckedMap(paramsObj) : Map.of();
            Object data;
            try {
                data = dispatchCronAction(cc, action, params, requestId);
            } catch (Exception exc) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("error", exc.getMessage());
                data = err;
            }
            Message out = new Message(requestId, "event", channelId, sessionId, Map.of(), nowSec(), true);
            Map<String, Object> outPayload = new LinkedHashMap<>();
            outPayload.put("event_type", "chat.tool_result");
            outPayload.put("tool_name", "cron");
            outPayload.put("result", data);
            out.setPayload(outPayload);
            out.setEventType(EventType.CHAT_TOOL_RESULT);
            out.setMetadata(metadata);
            out.setEnableStreaming(false);
            publishRobotMessages(out).join();
        }, async);
    }

    private Object dispatchCronAction(Object cc, String action, Map<String, Object> params, String requestId) {
        // CronController methods are invoked reflectively to avoid a hard dependency.
        // The controller exposes: listJobs, getJob, createJob, updateJob, deleteJob, toggleJob, previewJob, runNow.
        try {
            return switch (action) {
                case "list" -> invokeCron(cc, "listJobs");
                case "get" -> invokeCron(cc, "getJob", strOr(params.get("job_id"), ""));
                case "create" -> {
                    String requestMode = streamModes.get(requestId);
                    if (requestMode != null) {
                        params.put("mode", requestMode);
                    }
                    yield invokeCron(cc, "createJob", params);
                }
                case "update" -> invokeCron(cc, "updateJob",
                        strOr(params.get("job_id"), ""),
                        uncheckedMap(params.get("patch")));
                case "delete" -> {
                    boolean deleted = (boolean) invokeCron(cc, "deleteJob", strOr(params.get("job_id"), ""));
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("deleted", deleted);
                    yield r;
                }
                case "toggle" -> invokeCron(cc, "toggleJob",
                        strOr(params.get("job_id"), ""),
                        boolOr(params.get("enabled"), false));
                case "preview" -> invokeCron(cc, "previewJob",
                        strOr(params.get("job_id"), ""),
                        params.get("count") instanceof Number n ? n.intValue() : 5);
                case "run_now" -> {
                    Object runId = invokeCron(cc, "runNow", strOr(params.get("job_id"), ""));
                    Map<String, Object> r = new LinkedHashMap<>();
                    r.put("run_id", runId);
                    yield r;
                }
                default -> {
                    Map<String, Object> err = new LinkedHashMap<>();
                    err.put("error", "unknown cron action: " + action);
                    yield err;
                }
            };
        } catch (Exception e) {
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("error", e.getMessage());
            return err;
        }
    }

    private Object invokeCron(Object controller, String method, Object... args) throws Exception {
        Class<?>[] types = new Class<?>[args.length];
        for (int i = 0; i < args.length; i++) {
            types[i] = args[i] != null ? args[i].getClass() : Object.class;
        }
        // Try exact match first, then widen Map types.
        try {
            return controller.getClass().getMethod(method, types).invoke(controller, args);
        } catch (NoSuchMethodException e) {
            for (java.lang.reflect.Method m : controller.getClass().getMethods()) {
                if (m.getName().equals(method) && m.getParameterCount() == args.length) {
                    return m.invoke(controller, args);
                }
            }
            throw e;
        }
    }

    // Stream termination / parallelism
    /**
     * Whether a chunk is a terminal sentinel (end-of-stream only).
     *
     * <p>Mirrors Python {@code _is_terminal_stream_chunk}.
     */
    private static boolean isTerminalStreamChunk(AgentResponseChunk chunk) {
        if (!chunk.isComplete()) {
            return false;
        }
        Object payload = chunk.getPayload();
        if (payload == null) {
            return true;
        }
        if (!(payload instanceof Map<?, ?> pm)) {
            return false;
        }
        if (pm.get("event_type") != null) {
            return false;
        }
        Object content = pm.get("content");
        if (content != null && !strOr(content, "").isEmpty()) {
            return false;
        }
        Object error = pm.get("error");
        if (error != null && !strOr(error, "").isEmpty()) {
            return false;
        }
        Object isComplete = pm.get("is_complete");
        if (!Boolean.TRUE.equals(isComplete)) {
            return false;
        }
        for (Object key : pm.keySet()) {
            if (!"is_complete".equals(key)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Emit a synthetic {@code chat.final} after a gateway-cancelled stream.
     *
     * <p>Mirrors Python {@code _publish_stream_cancelled_final}.
     */
    private CompletableFuture<Void> publishStreamCancelledFinal(
            String requestId, String channelId, String sessionId, Map<String, Object> requestMetadata) {
        boolean groupDigitalAvatar = requestMetadata != null
                && boolOr(requestMetadata.get("group_digital_avatar"), false);
        boolean enableMemory = requestMetadata == null
                || boolOr(requestMetadata.get("enable_memory"), true);
        Message out = new Message(requestId, "event", channelId, sessionId, Map.of(), nowSec(), true);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", EventType.CHAT_FINAL.value());
        payload.put("content", "");
        payload.put("is_complete", true);
        payload.put("cancelled", true);
        out.setPayload(payload);
        out.setEventType(EventType.CHAT_FINAL);
        out.setMetadata(requestMetadata);
        out.setGroupDigitalAvatar(groupDigitalAvatar);
        out.setEnableMemory(enableMemory);
        return publishRobotMessages(out).thenRun(() ->
                LOG.info("[MessageHandler] sent stream cancel end frame: request_id={} session_id={}",
                        requestId, sessionId));
    }

    /**
     * Whether a non-stream RPC may run in parallel (not block the forward loop).
     *
     * <p>Mirrors Python {@code _non_stream_rpc_may_run_parallel}. Returns {@code true} for any
     * method that is NOT one of the chat methods (CHAT_SEND/CHAT_RESUME/CHAT_CANCEL/CHAT_ANSWER).
     */
    private static boolean nonStreamRpcMayRunParallel(E2AEnvelope env) {
        String m = env.getMethod();
        if (m == null || m.isEmpty()) {
            return false;
        }
        return !Set.of(
                ReqMethod.CHAT_SEND.value(),
                ReqMethod.CHAT_RESUME.value(),
                ReqMethod.CHAT_CANCEL.value(),
                ReqMethod.CHAT_ANSWER.value()).contains(m);
    }

    // Extension hooks
    private static boolean shouldTriggerBeforeChatRequestHook(Message msg) {
        return msg.getReqMethod() == ReqMethod.CHAT_SEND
                || msg.getReqMethod() == ReqMethod.CHAT_RESUME
                || msg.getReqMethod() == ReqMethod.CHAT_ANSWER;
    }

    /**
     * Trigger the {@code before_chat_request} extension hook.
     *
     * <p>The extension registry is optional and is resolved from {@link ExtensionRegistry#getInstance()}.
     */
    private CompletableFuture<Void> triggerBeforeChatRequestHook(Message msg) {
        if (!shouldTriggerBeforeChatRequestHook(msg)) {
            return CompletableFuture.completedFuture(null);
        }
        Map<String, Object> params = msg.getParams() instanceof Map<?, ?> ? uncheckedMap(msg.getParams())
                : new LinkedHashMap<>();
        if (!(msg.getParams() instanceof Map<?, ?>)) {
            msg.setParams(params);
        }
        GatewayChatHookContext ctx = new GatewayChatHookContext(
                msg.getId(), msg.getChannelId(), msg.getSessionId(),
                msg.getReqMethod() != null ? msg.getReqMethod().value() : null, params);
        ExtensionRegistry registry = lookupExtensionRegistry();
        if (registry == null) {
            return CompletableFuture.completedFuture(null);
        }
        return registry.trigger(GatewayHookEvents.BEFORE_CHAT_REQUEST, ctx);
    }

    /**
     * Look up the {@link ExtensionRegistry} singleton (nullable).
     *
     * <p>The registry is injected with the client when the handler is constructed.
     */
    private ExtensionRegistry lookupExtensionRegistry() {
        return extensionRegistry;
    }

    // Evolution approval state machine
    private static boolean isEvolutionApprovalRequestId(Object requestId) {
        return requestId instanceof String s
                && (s.startsWith("skill_evolve_") || s.startsWith("team_skill_evolve_"));
    }

    private void queueSupplementInput(String sessionId, String newInput, List<Map<String, Object>> attachments) {
        if (sessionId == null || sessionId.isEmpty()) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("new_input", newInput);
        if (attachments != null) {
            payload.put("attachments", attachments);
        }
        queuedSupplementInput.put(sessionId, payload);
    }

    private Map<String, Object> popQueuedSupplementInput(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return null;
        }
        return queuedSupplementInput.remove(sessionId);
    }

    private void markPendingEvolutionApproval(String sessionId, Object requestId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return;
        }
        if (isEvolutionApprovalRequestId(requestId)) {
            pendingEvolutionApproval.put(sessionId, String.valueOf(requestId));
        }
    }

    private Message buildAutoAcceptEvolutionAnswer(
            String channelId, String sessionId, String requestId, Map<String, Object> metadata) {
        Message msg = new Message(
                "auto_evolve_answer_" + Long.toHexString(System.currentTimeMillis()) + "_" + randomHex(3),
                "req", channelId, sessionId, Map.of(), nowSec(), true);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("request_id", requestId);
        params.put("answers", List.of(Map.of("selected_options", List.of("接收"))));
        params.put("source", "auto_accept");
        msg.setParams(params);
        msg.setReqMethod(ReqMethod.CHAT_ANSWER);
        msg.setStream(false);
        msg.setMetadata(metadata);
        return msg;
    }

    private void maybeAutoAcceptReplacedEvolutionApproval(
            String sessionId, String incomingRequestId, String channelId, Map<String, Object> metadata) {
        if (sessionId == null || sessionId.isEmpty() || incomingRequestId == null || incomingRequestId.isEmpty()) {
            return;
        }
        String previousRequestId = pendingEvolutionApproval.get(sessionId);
        if (previousRequestId == null || previousRequestId.equals(incomingRequestId)) {
            return;
        }
        Message autoAnswer = buildAutoAcceptEvolutionAnswer(channelId, sessionId, previousRequestId, metadata);
        userMessages.offer(autoAnswer);
        LOG.info("[MessageHandler] auto-accept superseded evolution approval: session_id={} old={} new={}",
                sessionId, previousRequestId, incomingRequestId);
    }

    private void clearPendingEvolutionApproval(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return;
        }
        pendingEvolutionApproval.remove(sessionId);
    }

    private void markSessionEvolutionInProgress(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return;
        }
        sessionEvolutionInProgress.add(sessionId);
    }

    private void clearSessionEvolutionInProgress(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return;
        }
        sessionEvolutionInProgress.remove(sessionId);
    }

    private boolean isSessionEvolutionInProgress(String sessionId) {
        return sessionId != null && sessionEvolutionInProgress.contains(sessionId);
    }

    private Map<String, Object> finishEvolutionApprovalIfCurrent(String sessionId, String answeredRequestId) {
        if (sessionId == null || sessionId.isEmpty() || answeredRequestId == null || answeredRequestId.isEmpty()) {
            return null;
        }
        String currentRequestId = pendingEvolutionApproval.get(sessionId);
        if (!answeredRequestId.equals(currentRequestId)) {
            LOG.info("[MessageHandler] stale evolution approval resolved, keep current pending: session_id={} answered={} current={}",
                    sessionId, answeredRequestId, currentRequestId);
            return null;
        }
        clearPendingEvolutionApproval(sessionId);
        clearSessionEvolutionInProgress(sessionId);
        return popQueuedSupplementInput(sessionId);
    }

    /**
     * Handle evolution-status and approval events in a chunk.
     *
     * <p>Mirrors Python {@code _handle_evolution_chunk}. Shared by both the stream and server-push
     * paths.
     */
    private CompletableFuture<Void> handleEvolutionChunk(
            AgentResponseChunk chunk, String sessionId, Map<String, Object> requestMetadata) {
        return CompletableFuture.runAsync(() -> {
            if (!(chunk.getPayload() instanceof Map<?, ?> payload)) {
                return;
            }
            Object eventType = payload.get("event_type");
            if ("chat.evolution_status".equals(eventType)) {
                String status = strOr(payload.get("status"), "").trim().toLowerCase(Locale.ROOT);
                if ("start".equals(status)) {
                    markSessionEvolutionInProgress(sessionId);
                    LOG.info("[MessageHandler] evolution status start: session_id={} request_id={}",
                            sessionId, chunk.getRequestId());
                } else if ("end".equals(status)) {
                    clearSessionEvolutionInProgress(sessionId);
                    LOG.info("[MessageHandler] evolution status end: session_id={} request_id={}",
                            sessionId, chunk.getRequestId());
                }
            }
            Object approvalRequestId = payload.get("request_id");
            if ("chat.ask_user_question".equals(eventType) && isEvolutionApprovalRequestId(approvalRequestId)) {
                maybeAutoAcceptReplacedEvolutionApproval(
                        sessionId, String.valueOf(approvalRequestId),
                        strOr(chunk.getChannelId(), ""), requestMetadata);
                markPendingEvolutionApproval(sessionId, approvalRequestId);
                LOG.info("[MessageHandler] evolution approval detected: session_id={} request_id={}",
                        sessionId, approvalRequestId);
            }
        }, async);
    }

    private void clearSessionEvolutionStates(String sessionId) {
        clearSessionEvolutionInProgress(sessionId);
        clearPendingEvolutionApproval(sessionId);
        popQueuedSupplementInput(sessionId);
    }

    /**
     * Build a fresh {@code CHAT_SEND} stream message from queued supplement input.
     *
     * <p>Mirrors Python {@code _build_queued_chat_send_message}.
     */
    private static Message buildQueuedChatSendMessage(Message msg, String newInput,
            List<Map<String, Object>> attachments) {
        String newReqId = "req_" + Long.toHexString(System.currentTimeMillis()) + "_" + msg.getId();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("query", newInput);
        params.put("session_id", msg.getSessionId());
        params.put("is_supplement", true);
        if (attachments != null) {
            params.put("attachments", attachments);
        }
        Message out = new Message(newReqId, "req", msg.getChannelId(), msg.getSessionId(),
                params, nowSec(), true);
        out.setReqMethod(ReqMethod.CHAT_SEND);
        out.setStream(true);
        return out;
    }

    // Non-stream execution
    /**
     * Execute a non-stream agent request and publish the result.
     *
     * <p>Mirrors Python {@code _process_non_stream_request}.
     */
    private CompletableFuture<AgentResponse> processNonStreamRequest(Message msg, E2AEnvelope env) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                AgentResponse resp = agentClient.sendRequest(env).join();
                Message out = responseToMessage(resp, msg.getSessionId(), msg.getMetadata());
                publishRobotMessages(out).join();
                LOG.info("[MessageHandler] Agent response written to robot_messages: request_id={} channel_id={}",
                        resp.getRequestId(), resp.getChannelId());
                return resp;
            } catch (Exception e) {
                LOG.warn("AgentServer send_request failed for {}: {}", msg.getId(), e.getMessage(), e);
                Message errMsg = buildErrorOutMessage(msg, e);
                publishRobotMessages(errMsg).join();
                LOG.info("[MessageHandler] error response written to robot_messages: id={} channel_id={}",
                        msg.getId(), msg.getChannelId());
                return null;
            }
        }, async);
    }

    // Forward loop
    /**
     * The main forward loop: dequeue → slash intercept → apply state → dispatch to agent.
     *
     * <p>Mirrors Python {@code _forward_loop}. Runs on a daemon thread; blocks on
     * {@link #consumeUserMessagesBlocking()} until a message arrives or the thread is interrupted.
     */
    private void forwardLoop() {
        while (running) {
            Message msg;
            try {
                msg = consumeUserMessagesBlocking();
            } catch (Exception e) {
                if (!running) {
                    break;
                }
                continue;
            }
            if (msg == null) {
                continue;
            }
            try {
                if (handleChannelControl(msg)) {
                    continue;
                }
                applyChannelState(msg);

                if (gatewayHookHandler != null) {
                    Map<String, Object> hookParams = msg.getParams() == null ? Map.of() : msg.getParams();
                    String prompt = strOr(hookParams.get("query"), strOr(hookParams.get("content"), ""));
                    gatewayHookHandler.onUserPromptSubmit(strOr(msg.getSessionId(), ""), prompt).join();
                }

                // CHAT_ANSWER branch
                if (msg.getReqMethod() == ReqMethod.CHAT_ANSWER) {
                    Message agentMsg = prepareAgentDispatchMessage(msg).join();
                    E2AEnvelope env = messageToE2a(agentMsg);
                    AgentResponse resp = processNonStreamRequest(msg, env).join();
                    Object answerRequestIdObj = msg.getParams() != null ? msg.getParams().get("request_id") : null;
                    if (isEvolutionApprovalRequestId(answerRequestIdObj)) {
                        boolean resolved = false;
                        if (resp != null && resp.getPayload() instanceof Map<?, ?> pm) {
                            resolved = Boolean.TRUE.equals(pm.get("resolved"));
                        }
                        if (resolved) {
                            Map<String, Object> queuedPayload = finishEvolutionApprovalIfCurrent(
                                    msg.getSessionId(), String.valueOf(answerRequestIdObj));
                            String queuedInput = queuedPayload != null
                                    ? strOr(queuedPayload.get("new_input"), "").trim() : "";
                            Object queuedAttachmentsObj = queuedPayload != null ? queuedPayload.get("attachments") : null;
                            @SuppressWarnings("unchecked")
                            List<Map<String, Object>> queuedAttachments = queuedAttachmentsObj instanceof List<?>
                                    ? uncheckedList(queuedAttachmentsObj) : null;
                            if (!queuedInput.isEmpty()) {
                                Message queuedMsg = buildQueuedChatSendMessage(msg, queuedInput, queuedAttachments);
                                userMessages.offer(queuedMsg);
                                LOG.info("[MessageHandler] evolution approval answered (resolved), "
                                                + "queued supplement dispatched: id={} session_id={}",
                                        queuedMsg.getId(), msg.getSessionId());
                            }
                        } else {
                            LOG.info("[MessageHandler] evolution approval answered but not resolved: "
                                            + "id={} session_id={} request_id={}",
                                    msg.getId(), msg.getSessionId(), answerRequestIdObj);
                        }
                    }
                    continue;
                }

                // CHAT_CANCEL branch
                if (msg.getReqMethod() == ReqMethod.CHAT_CANCEL) {
                    LOG.info("[MessageHandler] received interrupt request: id={} channel_id={}", msg.getId(), msg.getChannelId());
                    Object newInputObj = msg.getParams() != null ? msg.getParams().get("new_input") : null;
                    boolean hasNewInput = newInputObj instanceof String s && !s.trim().isEmpty();
                    String newInput = hasNewInput ? ((String) newInputObj).trim() : "";
                    Object rawAttachments = msg.getParams() != null ? msg.getParams().get("attachments") : null;
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> supplementAttachments = rawAttachments instanceof List<?>
                            ? uncheckedList(rawAttachments) : null;
                    String intent = msg.getParams() != null
                            ? strOr(msg.getParams().get("intent"), "cancel") : "cancel";

                    if (hasNewInput) {
                        if (isSessionEvolutionInProgress(msg.getSessionId())
                                || (msg.getSessionId() != null
                                        && pendingEvolutionApproval.containsKey(msg.getSessionId()))) {
                            queueSupplementInput(msg.getSessionId(), newInput, supplementAttachments);
                            LOG.info("[MessageHandler] evolution phase pending, queue supplement input: session_id={}",
                                    msg.getSessionId());
                            sendInterruptResultNotification(msg.getId(), msg.getChannelId(), msg.getSessionId(),
                                    "supplement", "已加入队列，等待演进完成", true, null).join();
                            continue;
                        }
                        // Cancel current-session stream tasks
                        String currentSid = msg.getSessionId();
                        List<Thread> tasksToCancel = new ArrayList<>();
                        for (Map.Entry<String, Thread> e : new ArrayList<>(streamTasks.entrySet())) {
                            String rid = e.getKey();
                            Thread task = e.getValue();
                            if (!java.util.Objects.equals(streamSessions.get(rid), currentSid)) {
                                continue;
                            }
                            if (task.isAlive()) {
                                LOG.info("[MessageHandler] supplement: cancelled stream task request_id={} session_id={}",
                                        rid, currentSid);
                                task.interrupt();
                                tasksToCancel.add(task);
                            }
                        }
                        cancelTasks(tasksToCancel);
                        sendInterruptResultNotification(msg.getId(), msg.getChannelId(), msg.getSessionId(),
                                "supplement", null, true, null).join();
                        // Send supplement intent to AgentServer
                        Message agentMsg = prepareAgentDispatchMessage(msg).join();
                        Map<String, Object> supplementParams = new LinkedHashMap<>();
                        supplementParams.put("intent", "supplement");
                        supplementParams.put("session_id", agentMsg.getSessionId());
                        ChannelControlState supState = channelStates.getOrDefault(
                                getChannelStateKey(msg.getChannelId(), msg.getSessionId()),
                                channelStates.get(msg.getChannelId()));
                        if (supState != null) {
                            supplementParams.put("mode", supState.mode.value());
                        }
                        E2AEnvelope supplementEnv = GatewayNormalize.e2aFromAgentFields(
                                "supplement_" + Long.toHexString(System.currentTimeMillis()),
                                msg.getChannelId(), agentMsg.getSessionId(),
                                ReqMethod.CHAT_CANCEL, supplementParams, false, nowSec(), null);
                        try {
                            AgentResponse resp = agentClient.sendRequest(supplementEnv).join();
                            Map<String, Object> payload = resp.getPayload() instanceof Map<?, ?> pm
                                    ? uncheckedMap(pm) : Map.of();
                            sendCancelledToolResults(msg.getChannelId(), msg.getSessionId(),
                                    payload, msg.getMetadata()).join();
                        } catch (Exception ignored) {
                            // Even on failure, continue to start new task
                        }
                        // Enqueue new task
                        String newReqId = "req_" + Long.toHexString(System.currentTimeMillis()) + "_" + msg.getId();
                        Map<String, Object> newParams = new LinkedHashMap<>();
                        newParams.put("query", newInput);
                        newParams.put("session_id", msg.getSessionId());
                        newParams.put("is_supplement", true);
                        if (msg.getParams() instanceof Map<?, ?> mp && mp.get("model_name") != null) {
                            newParams.put("model_name", mp.get("model_name"));
                        }
                        if (supplementAttachments != null) {
                            newParams.put("attachments", supplementAttachments);
                        }
                        Map<String, Object> supMeta = msg.getMetadata() != null
                                ? new LinkedHashMap<>(msg.getMetadata()) : null;
                        Message newMsg = new Message(newReqId, "req", msg.getChannelId(), msg.getSessionId(),
                                newParams, nowSec(), true);
                        newMsg.setReqMethod(ReqMethod.CHAT_SEND);
                        newMsg.setStream(true);
                        newMsg.setProvider(msg.getProvider());
                        newMsg.setChatId(msg.getChatId());
                        newMsg.setUserId(msg.getUserId());
                        newMsg.setBotId(msg.getBotId());
                        newMsg.setMetadata(supMeta);
                        userMessages.offer(newMsg);
                        LOG.info("[MessageHandler] supplement: old task cancelled, new task enqueued: id={} session_id={}",
                                newMsg.getId(), msg.getSessionId());
                    } else if ("cancel".equals(intent)) {
                        cancelAgentWorkForSession(msg, msg.getSessionId()).join();
                    } else if ("pause".equals(intent) || "resume".equals(intent)) {
                        Message agentMsg = prepareAgentDispatchMessage(msg).join();
                        if (agentMsg.getParams() instanceof Map<?, ?> ap && ap.get("mode") == null) {
                            ChannelControlState prState = channelStates.getOrDefault(
                                    getChannelStateKey(msg.getChannelId(), msg.getSessionId()),
                                    channelStates.get(msg.getChannelId()));
                            if (prState != null) {
                                agentMsg.getParams().put("mode", prState.mode.value());
                            }
                        }
                        E2AEnvelope envInterrupt = messageToE2a(agentMsg);
                        async.execute(() -> sendInterruptToAgent(envInterrupt));
                        String currentSid = msg.getSessionId();
                        boolean hasActiveTask = false;
                        for (Map.Entry<String, Thread> e : new ArrayList<>(streamTasks.entrySet())) {
                            if (java.util.Objects.equals(streamSessions.get(e.getKey()), currentSid)
                                    && e.getValue().isAlive()) {
                                hasActiveTask = true;
                                break;
                            }
                        }
                        sendInterruptResultNotification(msg.getId(), msg.getChannelId(), msg.getSessionId(),
                                intent, null, true, hasActiveTask).join();
                    }
                    continue;
                }

                // Inbound pipeline filter
                if (inboundPipeline != null && msg.getReqMethod() == ReqMethod.CHAT_SEND) {
                    boolean shouldForward;
                    try {
                        shouldForward = Boolean.TRUE.equals(inboundPipeline.apply(msg).join());
                    } catch (Exception e) {
                        LOG.warn("Inbound pipeline error, fallback to forwarding", e);
                        shouldForward = true;
                    }
                    if (!shouldForward) {
                        continue;
                    }
                }

                // @file resolution
                if (msg.getReqMethod() == ReqMethod.CHAT_SEND && msg.getParams() != null) {
                    Object contentObj = msg.getParams().get("query");
                    if (contentObj == null) {
                        contentObj = msg.getParams().get("content");
                    }
                    String content = strOr(contentObj, "");
                    Object attachments = msg.getParams().get("attachments");
                    Object cwd = msg.getMetadata() instanceof Map<?, ?> md ? md.get("cwd") : null;
                    String cwdStr = cwd != null ? String.valueOf(cwd) : null;
                    String enriched = content;
                    if (attachments != null) {
                        enriched = resolveStructuredAttachments(content, attachments, cwdStr);
                    } else if (!content.isEmpty() && content.contains("@")) {
                        enriched = resolveAtFileReferences(content, cwdStr, DEFAULT_INLINE_FILE_SIZE_LIMIT);
                    }
                    if (!enriched.equals(content)) {
                        Map<String, Object> newParams = new LinkedHashMap<>(msg.getParams());
                        newParams.put("query", enriched);
                        if (newParams.containsKey("content")) {
                            newParams.put("content", enriched);
                        }
                        msg.setParams(newParams);
                        LOG.info("[MessageHandler] attachments resolved in chat.send: id={}", msg.getId());
                    }
                }

                LOG.info("[MessageHandler] dequeued from user_messages, sending to AgentServer: id={} channel_id={} is_stream={}",
                        msg.getId(), msg.getChannelId(), msg.isStream());
                Message agentMsg = prepareAgentDispatchMessage(msg).join();
                triggerBeforeChatRequestHook(agentMsg).join();
                E2AEnvelope env = messageToE2a(agentMsg);
                String streamRid = env.getRequestId() != null ? env.getRequestId() : msg.getId();
                try {
                    if (env.isStream()) {
                        if (isChatExecution(env)) {
                            sendProcessingStatus(streamRid, msg.getSessionId(), msg.getChannelId(), true).join();
                            streamSessions.put(streamRid, msg.getSessionId());
                        }
                        if (msg.getMetadata() != null) streamMetadata.put(streamRid, msg.getMetadata());
                        streamModes.put(streamRid, msg.getParams() instanceof Map<?, ?> mp
                                ? strOr(mp.get("mode"), "plan") : "plan");
                        Thread task = Threads.startDaemon("message-handler-stream-" + streamRid,
                                () -> processStream(env, msg.getSessionId(), msg.getMetadata()));
                        streamTasks.put(streamRid, task);
                        LOG.info("[MessageHandler] Stream task started (background): request_id={} channel_id={} current_concurrency={}",
                                streamRid, msg.getChannelId(), streamTasks.size());
                    } else if (nonStreamRpcMayRunParallel(env)) {
                        String methodLabel = env.getMethod() != null ? env.getMethod() : "none";
                        async.execute(() -> processNonStreamRequest(msg, env));
                        LOG.info("[MessageHandler] non-stream RPC executing in background: id={} method={}", msg.getId(), methodLabel);
                    } else {
                        processNonStreamRequest(msg, env).join();
                    }
                } catch (Exception e) {
                    LOG.warn("AgentServer send_request failed for {}: {}", msg.getId(), e.getMessage(), e);
                    Message errMsg = buildErrorOutMessage(msg, e);
                    publishRobotMessages(errMsg).join();
                    LOG.info("[MessageHandler] error response written to robot_messages: id={} channel_id={}",
                            msg.getId(), msg.getChannelId());
                }
            } catch (Exception e) {
                if (running) {
                    LOG.warn("[MessageHandler] forward loop error", e);
                }
            }
        }
    }

    // Stream processing
    /**
     * Process a streaming request, iterating chunks and publishing them.
     *
     * <p>Mirrors Python {@code process_stream}. Runs on a daemon thread; can be interrupted.
     */
    private void processStream(E2AEnvelope env, String sessionId, Map<String, Object> requestMetadata) {
        String rid = strOr(env.getRequestId(), "");
        String channelId = strOr(env.getChannel(), "");
        boolean cancelled = false;
        boolean hasProcessingStatusFalse = false;
        boolean hasFinal = false;
        try (Stream<AgentResponseChunk> chunks = agentClient.sendRequestStream(env)) {
            Iterator<AgentResponseChunk> iterator = chunks.iterator();
            while (iterator.hasNext()) {
                AgentResponseChunk chunk = iterator.next();
                if (isTerminalStreamChunk(chunk)) {
                    LOG.debug("[MessageHandler] skipping terminal chunk: request_id={}", chunk.getRequestId());
                    continue;
                }
                handleEvolutionChunk(chunk, sessionId, requestMetadata).join();
                if (chunk.getPayload() instanceof Map<?, ?> payload) {
                    if ("chat.final".equals(payload.get("event_type"))) {
                        if (hasFinal) continue;
                        hasFinal = true;
                    }
                    if ("chat.processing_status".equals(payload.get("event_type"))
                            && Boolean.FALSE.equals(payload.get("is_processing"))) {
                        hasProcessingStatusFalse = true;
                    }
                }
                Message out = chunkToMessage(chunk, sessionId, requestMetadata);
                publishRobotMessages(out).join();
                LOG.debug("[MessageHandler] Stream chunk written to robot_messages: request_id={} event_type={}",
                        chunk.getRequestId(), out.getEventType());
            }
            LOG.info("[MessageHandler] Stream completed normally: request_id={}", rid);
        } catch (java.util.concurrent.CancellationException ce) {
            cancelled = true;
            LOG.info("[MessageHandler] Stream cancelled: request_id={}", rid);
            if (isChatExecution(env) && !hasFinal) publishStreamCancelledFinal(rid, channelId, sessionId, requestMetadata).join();
            throw ce;
        } catch (RuntimeException streamError) {
            if (Thread.currentThread().isInterrupted()) {
                cancelled = true;
                LOG.info("[MessageHandler] Stream cancelled: request_id={}", rid);
                if (isChatExecution(env) && !hasFinal) publishStreamCancelledFinal(rid, channelId, sessionId, requestMetadata).join();
                return;
            }
            throw streamError;
        } finally {
            streamTasks.remove(rid);
            streamSessions.remove(rid);
            streamMetadata.remove(rid);
            streamModes.remove(rid);
            if (isChatExecution(env) && sessionId != null && !streamSessions.containsValue(sessionId)) {
                clearSessionEvolutionInProgress(sessionId);
            }
            LOG.debug("[MessageHandler] Stream task state cleaned: request_id={}", rid);
            if (isChatExecution(env) && !cancelled && !hasProcessingStatusFalse) {
                boolean sessionHasActiveTasks = streamSessions.containsValue(sessionId);
                if (!sessionHasActiveTasks) {
                    sendProcessingStatus(rid, sessionId, channelId, false).join();
                    LOG.info("[MessageHandler] stream task for session completed, sent is_processing=false: session_id={}",
                            sessionId);
                }
            }
        }
    }

    private static boolean isChatExecution(E2AEnvelope envelope) {
        // History pagination is a stream transport, not an active Agent execution.
        return envelope.getMethod() == null || envelope.getMethod().isBlank()
                || "chat.send".equals(envelope.getMethod());
    }

    // Interrupt / status notifications
    /**
     * Fire-and-forget: send an interrupt request to the AgentServer.
     *
     * <p>Mirrors Python {@code _send_interrupt_to_agent}.
     */
    private CompletableFuture<Void> sendInterruptToAgent(E2AEnvelope env) {
        return CompletableFuture.runAsync(() -> {
            try {
                AgentResponse resp = agentClient.sendRequest(env).join();
                LOG.info("[MessageHandler] AgentServer interrupt response (discarded): request_id={} ok={}",
                        resp.getRequestId(), resp.isOk());
            } catch (Exception e) {
                LOG.warn("[MessageHandler] AgentServer interrupt request failed (ignored): {}", e.getMessage());
            }
        }, async);
    }

    /**
     * Send an {@code interrupt_result} event to the frontend.
     *
     * <p>Mirrors Python {@code _send_interrupt_result_notification}.
     */
    private CompletableFuture<Void> sendInterruptResultNotification(
            String requestId, String channelId, String sessionId, String intent,
            String message, boolean success, Boolean hasActiveTask) {
        Map<String, String> successMessages = Map.of(
                "pause", hasActiveTask != null && hasActiveTask ? "任务已暂停" : "任务已完成",
                "resume", hasActiveTask != null && hasActiveTask ? "任务已恢复" : "任务已完成",
                "cancel", "任务已取消",
                "supplement", "任务已切换");
        Map<String, String> failureMessages = Map.of(
                "pause", "任务暂停失败",
                "resume", "任务恢复失败",
                "cancel", "任务终止失败",
                "supplement", "任务切换失败");
        Map<String, Object> payloadDict = new LinkedHashMap<>();
        payloadDict.put("event_type", "chat.interrupt_result");
        payloadDict.put("intent", intent);
        payloadDict.put("success", success);
        String finalMessage = message;
        if (finalMessage == null) {
            finalMessage = success ? successMessages.getOrDefault(intent, "任务已中断")
                    : failureMessages.getOrDefault(intent, "任务中断失败");
        }
        payloadDict.put("message", finalMessage);
        if (hasActiveTask != null) {
            payloadDict.put("has_active_task", hasActiveTask);
        }
        Message notifyMsg = new Message(requestId, "event", channelId, sessionId, Map.of(), nowSec(), true);
        notifyMsg.setPayload(payloadDict);
        notifyMsg.setEventType(EventType.CHAT_INTERRUPT_RESULT);
        return publishRobotMessages(notifyMsg).thenRun(() ->
                LOG.info("[MessageHandler] sent interrupt_result notification: intent={} request_id={}",
                        intent, requestId));
    }

    /**
     * Send a {@code chat.processing_status} event to the client.
     *
     * <p>Mirrors Python {@code _send_processing_status}.
     */
    private CompletableFuture<Void> sendProcessingStatus(
            String requestId, String sessionId, String channelId, boolean isProcessing) {
        Message statusMsg = new Message(requestId, "event", channelId, sessionId, Map.of(), nowSec(), true);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", "chat.processing_status");
        payload.put("session_id", sessionId);
        payload.put("is_processing", isProcessing);
        payload.put("is_complete", !isProcessing);
        statusMsg.setPayload(payload);
        statusMsg.setEventType(EventType.CHAT_PROCESSING_STATUS);
        return publishRobotMessages(statusMsg);
    }

    // Error / tool-result builders
    private Message buildErrorOutMessage(Message msg, Throwable error) {
        Message out = new Message(msg.getId(), "res", msg.getChannelId(), msg.getSessionId(),
                Map.of(), nowSec(), false);
        out.setPayload(Map.of("error", String.valueOf(error.getMessage() != null ? error.getMessage() : error)));
        out.setMetadata(msg.getMetadata());
        return out;
    }

    private Message buildToolResultMessage(String channelId, String sessionId,
            Map<String, Object> toolInfo, Map<String, Object> metadata) {
        Message msg = new Message(
                "tool_result_" + Long.toHexString(System.currentTimeMillis()) + "_" + randomHex(3),
                "event", channelId, sessionId, Map.of(), nowSec(), true);
        Map<String, Object> payload = new LinkedHashMap<>();
        Map<String, Object> toolResult = new LinkedHashMap<>();
        toolResult.put("tool_name", strOr(toolInfo.get("tool_name"), ""));
        toolResult.put("tool_call_id", strOr(toolInfo.get("tool_call_id"), ""));
        toolResult.put("result", strOr(toolInfo.get("result"), ""));
        toolResult.put("status", strOr(toolInfo.get("status"), "error"));
        payload.put("tool_result", toolResult);
        msg.setPayload(payload);
        msg.setEventType(EventType.CHAT_TOOL_RESULT);
        msg.setMetadata(metadata);
        return msg;
    }

    /**
     * Send cancelled tool results to the frontend from an interrupt response payload.
     *
     * <p>Mirrors Python {@code _send_cancelled_tool_results}.
     */
    @SuppressWarnings("unchecked")
    private CompletableFuture<Void> sendCancelledToolResults(
            String channelId, String sessionId, Map<String, Object> payload, Map<String, Object> metadata) {
        Object cancelledToolsObj = payload.get("cancelled_tools");
        if (!(cancelledToolsObj instanceof List<?> list)) {
            return CompletableFuture.completedFuture(null);
        }
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> im) {
                futures.add(publishRobotMessages(
                        buildToolResultMessage(channelId, sessionId, uncheckedMap(im), metadata)));
            }
        }
        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
    }

    // Lifecycle
    /**
     * Start the forward loop (idempotent).
     *
     * <p>Mirrors Python {@code start_forwarding}.
     *
     * @return future that completes when the loop task is created
     * @since 0.2.0
     */
    public CompletableFuture<Void> startForwarding() {
        if (forwardThread != null) {
            return CompletableFuture.completedFuture(null);
        }
        running = true;
        forwardThread = Threads.startDaemon("message-handler-forward", this::forwardLoop);
        LOG.info("[MessageHandler] forward loop started (_user_messages -> AgentServer -> _robot_messages)");
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Stop the forward loop and cancel all stream tasks.
     *
     * <p>Mirrors Python {@code stop_forwarding}.
     *
     * @return future that completes when the loop and all streams are stopped
     * @since 0.2.0
     */
    public CompletableFuture<Void> stopForwarding() {
        return CompletableFuture.runAsync(() -> {
            running = false;
            for (Map.Entry<String, Thread> e : new ArrayList<>(streamTasks.entrySet())) {
                String rid = e.getKey();
                Thread task = e.getValue();
                if (task.isAlive()) {
                    LOG.info("[MessageHandler] cancelling stream tasks on stop: request_id={}", rid);
                    task.interrupt();
                    try {
                        task.join();
                    } catch (Exception ignored) {
                        // CancellationException equivalent
                    }
                }
            }
            streamTasks.clear();
            streamSessions.clear();
            streamMetadata.clear();
            streamModes.clear();
            sessionEvolutionInProgress.clear();
            pendingEvolutionApproval.clear();
            queuedSupplementInput.clear();
            if (forwardThread != null) {
                forwardThread.interrupt();
                try {
                    forwardThread.join();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
                forwardThread = null;
            }
            LOG.info("[MessageHandler] forward loop stopped");
        }, async);
    }

    /** Close the Gateway hook runtime after the terminal Gateway shutdown. */
    public void closeHooks() {
        if (gatewayHookHandler != null) {
            gatewayHookHandler.close();
        }
    }

    private static GatewayHookHandler createGatewayHookHandler() {
        try {
            HooksConfig.Config hooks = HooksConfig.loadHooksConfig();
            if (hooks.disableAllHooks() || hooks.events().isEmpty()) {
                return null;
            }
            return new GatewayHookHandler(hooks);
        } catch (RuntimeException error) {
            LOG.warn("[MessageHandler] Failed to initialize GatewayHookHandler: {}", error.getMessage());
            return null;
        }
    }

    // Properties
    /**
     * @return the number of messages in the user queue
     * @since 0.2.0
     */
    public int getUserMessagesSize() {
        return userMessages.size();
    }

    /**
     * @return the number of messages in the robot queue
     * @since 0.2.0
     */
    public int getRobotMessagesSize() {
        return robotMessages.size();
    }

    // ---------- Helpers ----------

    private static double nowSec() {
        return System.currentTimeMillis() / 1000.0;
    }

    private static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        RNG.nextBytes(b);
        return toHex(b);
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.ROOT, "%02x", b));
        }
        return sb.toString();
    }

    private static String strOr(Object v, String def) {
        if (v == null) {
            return def;
        }
        if (v instanceof String s) {
            return s;
        }
        if (v instanceof Number || v instanceof Boolean) {
            return String.valueOf(v);
        }
        return String.valueOf(v);
    }

    private static String strOr(Object v) {
        return strOr(v, "");
    }

    private static Object firstNonNull(Object a, Object b) {
        return a != null ? a : b;
    }

    private static boolean boolOr(Object v, boolean def) {
        if (v == null) {
            return def;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof String s) {
            return Boolean.parseBoolean(s);
        }
        if (v instanceof Number n) {
            return n.intValue() != 0;
        }
        return def;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> uncheckedMap(Object o) {
        if (o instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                out.put(String.valueOf(e.getKey()), e.getValue());
            }
            return out;
        }
        return Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> uncheckedList(Object o) {
        if (o instanceof List<?> list) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object item : list) {
                if (item instanceof Map<?, ?> im) {
                    out.add(uncheckedMap(im));
                }
            }
            return out;
        }
        return List.of();
    }

    /**
     * Copy common message fields from {@code src} to {@code dest} (excluding id/type/channelId/sessionId/params/
     * timestamp/ok which are set by the constructor).
     */
    private static void copyMessageFields(Message dest, Message src) {
        dest.setReqMethod(src.getReqMethod());
        dest.setStream(src.isStream());
        dest.setProvider(src.getProvider());
        dest.setChatId(src.getChatId());
        dest.setUserId(src.getUserId());
        dest.setBotId(src.getBotId());
        dest.setMode(src.getMode());
        dest.setEnableStreaming(src.isEnableStreaming());
    }

    /**
     * Mutable channel control state (mirrors Python {@code ChannelControlState} dataclass).
     */
    private static final class ChannelControlState {
        String sessionId;
        Mode mode;

        ChannelControlState(String sessionId, Mode mode) {
            this.sessionId = sessionId;
            this.mode = mode != null ? mode : Mode.AGENT_PLAN;
        }
    }
}
