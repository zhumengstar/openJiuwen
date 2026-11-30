/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.tui;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BiFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.ModelConfiguration;
import com.openjiuwen.swarm.common.ModelConfiguration.ModelProfile;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.common.Version;
import com.openjiuwen.swarm.gateway.channel_manager.web.ModelProbe;
import com.openjiuwen.swarm.gateway.routing.AgentServerClient;
import com.openjiuwen.swarm.gateway.routing.GatewayRouteBinding;
import com.openjiuwen.swarm.gateway.routing.WebSocketAgentServerClient;

/**
 * Registers terminal-client RPC handlers and builds the TUI route binding.
 *
 * <p>{@link #buildCliRouteBinding(CliRouteBindParams)} returns the binding installed by the
 * Gateway at startup. Locally handled methods respond through the owning Gateway; remaining
 * methods can continue to AgentServer according to {@link #CLI_FORWARD_REQ_METHODS}.
 *
 * @since 0.2.0
 */
public final class TuiConnect {

    private static final Logger LOG = LoggerFactory.getLogger(TuiConnect.class);

    /** Default TUI route path. */
    public static final String DEFAULT_PATH = "/tui";

    /** Default TUI channel id. */
    public static final String DEFAULT_CHANNEL_ID = "tui";

    /** Env-var keys mapped to frontend config parameter keys (mirrors Python {@code _CLI_CONFIG_SET_ENV_MAP}). */
    static final Map<String, String> CLI_CONFIG_SET_ENV_MAP = Map.ofEntries(
            Map.entry("model_provider", "MODEL_PROVIDER"),
            Map.entry("model", "MODEL_NAME"),
            Map.entry("api_base", "API_BASE"),
            Map.entry("api_key", "API_KEY"),
            Map.entry("video_api_base", "VIDEO_API_BASE"),
            Map.entry("video_api_key", "VIDEO_API_KEY"),
            Map.entry("video_model", "VIDEO_MODEL_NAME"),
            Map.entry("video_provider", "VIDEO_PROVIDER"),
            Map.entry("audio_api_base", "AUDIO_API_BASE"),
            Map.entry("audio_api_key", "AUDIO_API_KEY"),
            Map.entry("audio_model", "AUDIO_MODEL_NAME"),
            Map.entry("audio_provider", "AUDIO_PROVIDER"),
            Map.entry("vision_api_base", "VISION_API_BASE"),
            Map.entry("vision_api_key", "VISION_API_KEY"),
            Map.entry("vision_model", "VISION_MODEL_NAME"),
            Map.entry("vision_provider", "VISION_PROVIDER"),
            Map.entry("email_address", "EMAIL_ADDRESS"),
            Map.entry("email_token", "EMAIL_TOKEN"),
            Map.entry("embed_api_key", "EMBED_API_KEY"),
            Map.entry("embed_api_base", "EMBED_API_BASE"),
            Map.entry("embed_model", "EMBED_MODEL"),
            Map.entry("jina_api_key", "JINA_API_KEY"),
            Map.entry("serper_api_key", "SERPER_API_KEY"),
            Map.entry("perplexity_api_key", "PERPLEXITY_API_KEY"),
            Map.entry("github_token", "GITHUB_TOKEN"),
            Map.entry("evolution_auto_scan", "EVOLUTION_AUTO_SCAN"),
            Map.entry("teamskills_market_url", "TEAM_SKILLS_HUB_BASE_URL"),
            Map.entry("teamskills_user_token", "TEAM_SKILLS_HUB_USER_TOKEN"),
            Map.entry("teamskills_system_token", "TEAM_SKILLS_HUB_SYSTEM_TOKEN"),
            Map.entry("teamskills_allowed_download_hosts", "TEAM_SKILLS_HUB_ALLOWED_DOWNLOAD_HOSTS")
    );

    /**
     * Methods the TUI always forwards to the agent server (mirrors Python {@code CLI_FORWARD_REQ_METHODS}).
     * Includes methods that have local handlers (chat.send, history.get, etc.) — those are handled locally
     * first, then forwarded if the local handler decides to.
     */
    public static final Set<String> CLI_FORWARD_REQ_METHODS = Set.of(
            // command.*
            "command.add_dir", "command.btw", "command.chrome", "command.compact",
            "command.compact_partial", "command.context", "command.recap", "command.diff",
            "command.simplify", "command.mcp", "command.resume", "command.sandbox",
            "command.session", "command.workflows", "command.status", "command.goal",
            // chat.*
            "chat.send", "chat.interrupt", "chat.resume", "chat.user_answer", "chat.swarmflow_reply",
            // history.*
            "history.get",
            // skills.*
            "skills.marketplace.list", "skills.list", "skills.installed", "skills.get",
            "skills.toggle", "skills.install", "skills.import_local",
            "skills.marketplace.add", "skills.marketplace.remove", "skills.marketplace.toggle",
            "skills.uninstall",
            "skills.skillnet.search", "skills.skillnet.install", "skills.skillnet.install_status",
            "skills.skillnet.evaluate",
            "skills.clawhub.get_token", "skills.clawhub.set_token", "skills.clawhub.search",
            "skills.clawhub.download",
            "skills.teamskillshub.info", "skills.teamskillshub.init", "skills.teamskillshub.validate",
            "skills.teamskillshub.pack", "skills.teamskillshub.search", "skills.teamskillshub.install",
            "skills.teamskillshub.publish", "skills.teamskillshub.delete",
            "skills.evolution.status", "skills.evolution.get", "skills.evolution.save",
            // plugins.*
            "plugins.list", "plugins.install", "plugins.uninstall",
            "plugins.enable", "plugins.disable", "plugins.reload",
            // permissions.*
            "permissions.tools.get", "permissions.tools.update", "permissions.tools.delete",
            "permissions.rules.get", "permissions.rules.create", "permissions.rules.update",
            "permissions.rules.delete",
            // extensions.*
            "extensions.list", "extensions.import", "extensions.delete", "extensions.toggle",
            // session.*
            "session.switch", "session.fork",
            // team.*
            "team.templates.list", "team.bindings.list", "team.binding.create",
            "team.binding.generate", "team.session.bind", "team.mq.publish", "team.human.message",
            // agents.*
            "agents.list", "agents.get", "agents.create", "agents.update", "agents.delete",
            "agents.enable", "agents.disable", "agents.tools_list",
            // schedule.*
            "schedule.check_config", "schedule.update_config", "schedule.create", "schedule.run",
            "schedule.list", "schedule.status", "schedule.logs", "schedule.cancel", "schedule.delete",
            // issue.*
            "issue.watch_once", "issue.state.list", "issue.matrix", "issue.delete"
    );

    /**
     * Methods forwarded only when no local handler is registered (mirrors Python
     * {@code CLI_FORWARD_NO_LOCAL_HANDLER_METHODS}). Excludes methods that always have local handlers
     * (chat.send/interrupt/resume/user_answer, history.get) — those are in {@link #CLI_FORWARD_REQ_METHODS} only.
     */
    public static final Set<String> CLI_FORWARD_NO_LOCAL_HANDLER_METHODS = Set.of(
            // command.*
            "command.add_dir", "command.btw", "command.chrome", "command.compact",
            "command.compact_partial", "command.context", "command.recap", "command.diff",
            "command.simplify", "command.mcp", "command.resume", "command.sandbox",
            "command.session", "command.workflows", "command.status", "command.goal",
            // skills.*
            "skills.marketplace.list", "skills.list", "skills.installed", "skills.get",
            "skills.toggle", "skills.install", "skills.import_local",
            "skills.marketplace.add", "skills.marketplace.remove", "skills.marketplace.toggle",
            "skills.uninstall",
            "skills.skillnet.search", "skills.skillnet.install", "skills.skillnet.install_status",
            "skills.skillnet.evaluate",
            "skills.clawhub.get_token", "skills.clawhub.set_token", "skills.clawhub.search",
            "skills.clawhub.download",
            "skills.teamskillshub.info", "skills.teamskillshub.init", "skills.teamskillshub.validate",
            "skills.teamskillshub.pack", "skills.teamskillshub.search", "skills.teamskillshub.install",
            "skills.teamskillshub.publish", "skills.teamskillshub.delete",
            "skills.evolution.status", "skills.evolution.get", "skills.evolution.save",
            // plugins.*
            "plugins.list", "plugins.install", "plugins.uninstall",
            "plugins.enable", "plugins.disable", "plugins.reload",
            // permissions.*
            "permissions.tools.get", "permissions.tools.update", "permissions.tools.delete",
            "permissions.rules.get", "permissions.rules.create", "permissions.rules.update",
            "permissions.rules.delete",
            // extensions.*
            "extensions.list", "extensions.import", "extensions.delete", "extensions.toggle",
            // session.*
            "session.switch", "session.fork",
            // team.*
            "team.templates.list", "team.bindings.list", "team.binding.create",
            "team.binding.generate", "team.session.bind", "team.mq.publish", "team.human.message",
            // agents.*
            "agents.list", "agents.get", "agents.create", "agents.update", "agents.delete",
            "agents.enable", "agents.disable", "agents.tools_list",
            // schedule.*
            "schedule.check_config", "schedule.update_config", "schedule.create", "schedule.run",
            "schedule.list", "schedule.status", "schedule.logs", "schedule.cancel", "schedule.delete",
            // issue.*
            "issue.watch_once", "issue.state.list", "issue.matrix", "issue.delete"
    );

    private TuiConnect() {
    }

    // functional types
    /**
     * Handler for a TUI RPC method, matching Python's {@code async def handler(ws, req_id, params, session_id)}.
     *
     * @since 0.2.0
     */
    @FunctionalInterface
    public interface TuiHandler {
        CompletableFuture<Void> handle(Object ws, String reqId, Map<String, Object> params, String sessionId);
    }

    /**
     * The owning gateway/channel that provides {@code register_local_handler} and {@code send_response}.
     *
     * <p>In Python this is the {@code GatewayServer} instance; Java surfaces only the two methods TuiConnect needs.
     *
     * @since 0.2.0
     */
    public interface TuiChannel {
        void registerLocalHandler(String path, String method, TuiHandler handler);

        CompletableFuture<Void> sendResponse(Object ws, String reqId, boolean ok,
                Map<String, Object> payload, String error, String code);
    }

    // bind params
    /**
     * Named bundle for {@link #registerCliHandlers}, mirroring Python's {@code CliHandlersBindParams} dataclass.
     *
     * @since 0.2.0
     */
    public static final class CliHandlersBindParams {
        private final TuiChannel channel;
        private final AgentServerClient agentClient;
        private final Object messageHandler;
        private final Object thirdAgent;
        private final Object onConfigSaved;
        private final String path;
        private final Object cronController;

        public CliHandlersBindParams(TuiChannel channel, AgentServerClient agentClient,
                Object messageHandler, Object onConfigSaved, String path) {
            this(channel, agentClient, messageHandler, null, onConfigSaved, path, null);
        }

        public CliHandlersBindParams(TuiChannel channel, AgentServerClient agentClient,
                Object messageHandler, Object thirdAgent, Object onConfigSaved,
                String path, Object cronController) {
            this.channel = channel;
            this.agentClient = agentClient;
            this.messageHandler = messageHandler;
            this.thirdAgent = thirdAgent;
            this.onConfigSaved = onConfigSaved;
            this.path = path != null ? path : DEFAULT_PATH;
            this.cronController = cronController;
        }

        public TuiChannel getChannel() { return channel; }
        public AgentServerClient getAgentClient() { return agentClient; }
        public Object getMessageHandler() { return messageHandler; }
        public Object getThirdAgent() { return thirdAgent; }
        public Object getOnConfigSaved() { return onConfigSaved; }
        public String getPath() { return path; }
        public Object getCronController() { return cronController; }
    }

    /**
     * Named bundle for {@link #buildCliRouteBinding}, mirroring Python's {@code CliRouteBindParams} dataclass.
     *
     * @since 0.2.0
     */
    public static final class CliRouteBindParams {
        private final AgentServerClient agentClient;
        private final Object messageHandler;
        private final Object thirdAgent;
        private final Object onConfigSaved;
        private final String path;
        private final String channelId;
        private final Object cronController;
        private final Object wsChannel;

        public CliRouteBindParams(AgentServerClient agentClient, Object messageHandler,
                Object onConfigSaved, String path, String channelId) {
            this(agentClient, messageHandler, null, onConfigSaved, path, channelId, null, null);
        }

        public CliRouteBindParams(AgentServerClient agentClient, Object messageHandler,
                Object thirdAgent, Object onConfigSaved, String path, String channelId,
                Object cronController, Object wsChannel) {
            this.agentClient = agentClient;
            this.messageHandler = messageHandler;
            this.thirdAgent = thirdAgent;
            this.onConfigSaved = onConfigSaved;
            this.path = path != null ? path : DEFAULT_PATH;
            this.channelId = channelId != null ? channelId : DEFAULT_CHANNEL_ID;
            this.cronController = cronController;
            this.wsChannel = wsChannel;
        }

        public AgentServerClient getAgentClient() { return agentClient; }
        public Object getMessageHandler() { return messageHandler; }
        public Object getThirdAgent() { return thirdAgent; }
        public Object getOnConfigSaved() { return onConfigSaved; }
        public String getPath() { return path; }
        public String getChannelId() { return channelId; }
        public Object getCronController() { return cronController; }
        public Object getWsChannel() { return wsChannel; }
    }

    // registration
    /**
     * Register all TUI RPC handlers onto the channel.
     *
     * @param bind the bind params
     * @since 0.2.0
     */
    public static void registerCliHandlers(CliHandlersBindParams bind) {
        TuiChannel channel = bind.getChannel();
        String path = bind.getPath();
        registerConfigHandlers(channel, bind, path);
        registerSessionHandlers(channel, bind, path);
        registerHistoryHandlers(channel, bind, path);
        registerChatHandlers(channel, bind, path);
        registerCommandHandlers(channel, bind, path);
        registerMemoryHandlers(channel, bind, path);
        registerCronHandlers(channel, bind, path);
        registerHooksHandlers(channel, bind, path);
        registerThirdAgentHandlers(channel, bind, path);
        registerHarmonyosHandlers(channel, bind, path);
        registerTuiMiscHandlers(channel, bind, path);
    }

    // helpers
    private static String strOrEmpty(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String strOrNull(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static boolean boolOr(Object value, boolean fallback) {
        if (value == null) return fallback;
        if (value instanceof Boolean b) return b;
        if (value instanceof String s) {
            if (s.equalsIgnoreCase("true") || s.equals("1") || s.equalsIgnoreCase("yes")) return true;
            if (s.equalsIgnoreCase("false") || s.equals("0") || s.equalsIgnoreCase("no")) return false;
        }
        if (value instanceof Number n) return n.intValue() != 0;
        return fallback;
    }

    private static int intOr(Object value, int fallback) {
        if (value == null) return fallback;
        if (value instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(value).strip());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static CompletableFuture<Void> ok(TuiChannel channel, Object ws, String reqId, Map<String, Object> payload) {
        return channel.sendResponse(ws, reqId, true, payload, null, null);
    }

    private static CompletableFuture<Void> fail(TuiChannel channel, Object ws, String reqId, String error, String code) {
        return channel.sendResponse(ws, reqId, false, null, error, code);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> m) {
            return new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) m);
        }
        return new LinkedHashMap<>();
    }

    private static boolean isServerReady(AgentServerClient ac) {
        return ac instanceof WebSocketAgentServerClient wsc && wsc.isServerReady();
    }

    // config handlers
    private static void registerConfigHandlers(TuiChannel channel, CliHandlersBindParams bind, String path) {
        channel.registerLocalHandler(path, "config.get", (ws, reqId, params, sessionId) -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : CLI_CONFIG_SET_ENV_MAP.entrySet()) {
                String envValue = System.getenv(entry.getValue());
                boolean sensitive = entry.getKey().contains("api_key") || entry.getKey().contains("token");
                payload.put(entry.getKey(), sensitive && envValue != null && !envValue.isBlank()
                        ? ModelConfiguration.MASKED_SECRET : envValue != null ? envValue : "");
            }
            ModelProfile activeModel = ModelConfiguration.active().orElse(null);
            if (activeModel != null) {
                payload.put("model", activeModel.modelName());
                payload.put("model_provider", activeModel.provider());
                payload.put("api_base", activeModel.apiBase());
                payload.put("api_key", activeModel.apiKey().isBlank()
                        ? "" : ModelConfiguration.MASKED_SECRET);
            }
            payload.put("api_key_configured", activeModel != null && !activeModel.apiKey().isBlank());
            payload.put("model_configured", activeModel != null && activeModel.configured());
            payload.put("app_version", Version.VERSION);
            try {
                Map<String, Object> raw = Config.getConfigRaw();
                Map<String, Object> setupGuide = asMap(raw.get("setup_guide"));
                payload.put("setup_guide_enabled", boolOr(setupGuide.get("enabled"), true) ? "true" : "false");
                Map<String, Object> react = asMap(raw.get("react"));
                Map<String, Object> ctxCfg = asMap(react.get("context_engine_config"));
                payload.put("context_engine_enabled", boolOr(ctxCfg.get("enabled"), false) ? "true" : "false");
                Map<String, Object> perm = asMap(raw.get("permissions"));
                payload.put("permissions_enabled", boolOr(perm.get("enabled"), false) ? "true" : "false");
                Map<String, Object> memory = asMap(raw.get("memory"));
                Map<String, Object> forbidden = asMap(memory.get("forbidden_memory_definition"));
                payload.put("memory_forbidden_enabled", boolOr(forbidden.get("enabled"), false) ? "true" : "false");
                payload.put("preferred_language", strOrEmpty(raw.get("preferred_language")).isEmpty()
                        ? "zh" : strOrEmpty(raw.get("preferred_language")));
            } catch (Exception e) {
                LOG.warn("[config.get] failed to load config: {}", e.getMessage());
            }
            return ok(channel, ws, reqId, payload);
        });

        channel.registerLocalHandler(path, "config.set", (ws, reqId, params, sessionId) -> {
            if (!(params instanceof Map<?, ?> values)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            for (Object key : values.keySet()) {
                if (!"setup_guide_enabled".equals(String.valueOf(key))) {
                    return fail(channel, ws, reqId,
                            "Configuration key is not implemented in the text-chat MVP: " + key,
                            "BAD_REQUEST");
                }
            }
            if (values.containsKey("setup_guide_enabled")) {
                Config.updateSetupGuideEnabledInConfig(boolOr(values.get("setup_guide_enabled"), true));
            }
            return ok(channel, ws, reqId, Map.of(
                    "updated", values.keySet().stream().map(String::valueOf).toList(),
                    "applied_without_restart", true));
        });

        channel.registerLocalHandler(path, "config.validate_model", (ws, reqId, params, sessionId) -> {
            if (!(params instanceof Map<?, ?> values)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            final ModelProfile profile;
            try {
                profile = ModelConfiguration.validationProfile(values);
            } catch (IllegalArgumentException error) {
                return fail(channel, ws, reqId, error.getMessage(), "BAD_REQUEST");
            }
            return CompletableFuture.runAsync(() -> {
                try {
                    ModelProbe.agentCore().validate(profile);
                } catch (Exception error) {
                    throw new CompletionException(error);
                }
            }).handle((ignored, error) -> error == null
                    ? ok(channel, ws, reqId, Map.of("valid", true, "model", profile.modelName()))
                    : fail(channel, ws, reqId, "Model request failed", "LLM_ERROR"))
                    .thenCompose(future -> future);
        });

        channel.registerLocalHandler(path, "models.list", (ws, reqId, params, sessionId) -> {
            try {
                List<Map<String, Object>> result = ModelConfiguration.profiles().stream()
                        .map(ModelProfile::toPublicMap).toList();
                String activeModel = ModelConfiguration.active().map(ModelProfile::modelName).orElse("");
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("models", result);
                payload.put("active_model", activeModel);
                return ok(channel, ws, reqId, payload);
            } catch (Exception e) {
                LOG.warn("[models.list] {}", e.getMessage());
                return fail(channel, ws, reqId, e.getMessage(), "INTERNAL_ERROR");
            }
        });
    }

    // Session

    private static void registerSessionHandlers(TuiChannel channel, CliHandlersBindParams bind, String path) {
        channel.registerLocalHandler(path, "session.list", (ws, reqId, params, sessionId) -> {
            int limit = 20;
            int offset = 0;
            if (params instanceof Map<?, ?> pm) {
                limit = intOr(pm.get("limit"), 20);
                offset = intOr(pm.get("offset"), 0);
            }
            limit = Math.max(1, Math.min(limit, 200));
            offset = Math.max(0, offset);
            LOG.warn("[session.list] not yet implemented (depends on server.runtime.session)");
            return ok(channel, ws, reqId, Map.of("sessions", List.of(), "total", 0, "limit", limit, "offset", offset));
        });

        channel.registerLocalHandler(path, "session.create", (ws, reqId, params, sessionId) -> {
            if (!(params instanceof Map<?, ?>)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            String sid = strOrEmpty(((Map<?, ?>) params).get("session_id")).strip();
            if (sid.isEmpty()) return fail(channel, ws, reqId, "session_id is required", "BAD_REQUEST");
            LOG.warn("[session.create] not yet implemented (depends on server.runtime.session)");
            return fail(channel, ws, reqId, "session.create not yet implemented", "INTERNAL_ERROR");
        });

        channel.registerLocalHandler(path, "session.delete", (ws, reqId, params, sessionId) -> {
            if (!(params instanceof Map<?, ?>)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            String sid = strOrEmpty(((Map<?, ?>) params).get("session_id")).strip();
            if (sid.isEmpty()) return fail(channel, ws, reqId, "session_id is required", "BAD_REQUEST");
            LOG.warn("[session.delete] not yet implemented (depends on server.runtime.session)");
            return fail(channel, ws, reqId, "session.delete not yet implemented", "INTERNAL_ERROR");
        });

        channel.registerLocalHandler(path, "session.rename", (ws, reqId, params, sessionId) -> {
            LOG.warn("[session.rename] not yet implemented (depends on server.runtime.session_rename)");
            return fail(channel, ws, reqId, "session.rename not yet implemented", "INTERNAL_ERROR");
        });

        channel.registerLocalHandler(path, "session.rewind", (ws, reqId, params, sessionId) -> {
            LOG.warn("[session.rewind] not yet implemented (depends on session_ops_service)");
            return fail(channel, ws, reqId, "session.rewind not yet implemented", "INTERNAL_ERROR");
        });

        channel.registerLocalHandler(path, "session.rewind_and_restore", (ws, reqId, params, sessionId) -> {
            LOG.warn("[session.rewind_and_restore] not yet implemented (depends on session_ops_service)");
            return fail(channel, ws, reqId, "session.rewind_and_restore not yet implemented", "INTERNAL_ERROR");
        });

        channel.registerLocalHandler(path, "session.restore_files", (ws, reqId, params, sessionId) -> {
            LOG.warn("[session.restore_files] not yet implemented (depends on session_ops_service)");
            return fail(channel, ws, reqId, "session.restore_files not yet implemented", "INTERNAL_ERROR");
        });
    }

    // history handlers
    private static void registerHistoryHandlers(TuiChannel channel, CliHandlersBindParams bind, String path) {
        channel.registerLocalHandler(path, "history.list_turns", (ws, reqId, params, sessionId) -> {
            LOG.warn("[history.list_turns] not yet implemented (depends on session_ops_service)");
            return fail(channel, ws, reqId, "history.list_turns not yet implemented", "INTERNAL_ERROR");
        });

        channel.registerLocalHandler(path, "history.get", (ws, reqId, params, sessionId) -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("accepted", true);
            payload.put("session_id", sessionId);
            if (params instanceof Map<?, ?> pm) {
                if (pm.containsKey("session_id")) payload.put("session_id", pm.get("session_id"));
                if (pm.containsKey("page_idx")) payload.put("page_idx", pm.get("page_idx"));
            }
            return ok(channel, ws, reqId, payload);
        });
    }

    // chat handlers
    private static void registerChatHandlers(TuiChannel channel, CliHandlersBindParams bind, String path) {
        channel.registerLocalHandler(path, "chat.send", (ws, reqId, params, sessionId) ->
                ok(channel, ws, reqId, Map.of("accepted", true, "session_id", sessionId)));

        channel.registerLocalHandler(path, "chat.resume", (ws, reqId, params, sessionId) ->
                ok(channel, ws, reqId, Map.of("accepted", true, "session_id", sessionId)));

        channel.registerLocalHandler(path, "chat.interrupt", (ws, reqId, params, sessionId) -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("accepted", true);
            payload.put("session_id", sessionId);
            if (params instanceof Map<?, ?> pm) {
                String intent = strOrNull(pm.get("intent"));
                if (intent != null && !intent.isEmpty()) payload.put("intent", intent);
            }
            return ok(channel, ws, reqId, payload);
        });

        channel.registerLocalHandler(path, "chat.user_answer", (ws, reqId, params, sessionId) -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("accepted", true);
            payload.put("session_id", sessionId);
            if (params instanceof Map<?, ?> pm) {
                String requestId = strOrNull(pm.get("request_id"));
                if (requestId != null && !requestId.isEmpty()) payload.put("request_id", requestId);
            }
            return ok(channel, ws, reqId, payload);
        });
    }

    // command handlers
    private static void registerCommandHandlers(TuiChannel channel, CliHandlersBindParams bind, String path) {
        // command.model — handles model add/switch/list/validate
        channel.registerLocalHandler(path, "command.model", (ws, reqId, params, sessionId) -> {
            if (!(params instanceof Map<?, ?>)) params = Map.of();
            Map<?, ?> pm = (Map<?, ?>) params;
            String action = strOrNull(pm.get("action"));
            String modelName = strOrNull(pm.get("model"));

            AgentServerClient ac = bind.getAgentClient();
            if (ac == null) {
                return fail(channel, ws, reqId, "agent client not available", "INTERNAL_ERROR");
            }

            if ("add_model".equals(action)) {
                String target = strOrEmpty(pm.get("target")).strip();
                if (target.isEmpty()) {
                    return fail(channel, ws, reqId, "Target model name (target) is required", "BAD_REQUEST");
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> configs = pm.get("config") instanceof Map<?, ?> c
                        ? new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) c) : new LinkedHashMap<>();
                Map<String, Object> clientCfg = new LinkedHashMap<>();
                String keyMap = strOrEmpty(configs.get("model"));
                putIfNonEmpty(clientCfg, "model_name", configs.get("model"));
                putIfNonEmpty(clientCfg, "client_provider", configs.get("provider"));
                putIfNonEmpty(clientCfg, "api_key", configs.getOrDefault("api_key", configs.get("key")));
                putIfNonEmpty(clientCfg, "api_base", configs.getOrDefault("api_base",
                        configs.getOrDefault("url", configs.get("base_url"))));
                Map<String, Object> modelConfig = new LinkedHashMap<>();
                putIfNonEmpty(modelConfig, "temperature", configs.get("temperature"));
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("model_client_config", clientCfg);
                entry.put("model_config_obj", modelConfig);
                entry.put("alias", target);
                try {
                    Config.addOrUpdateModelInConfig(target, entry);
                    return ok(channel, ws, reqId, Map.of("ok", true, "model", target));
                } catch (Exception e) {
                    LOG.warn("[command.model] add_model failed: {}", e.getMessage());
                    return fail(channel, ws, reqId, e.getMessage(), "INTERNAL_ERROR");
                }
            } else if ("switch".equals(action) || "switch_model".equals(action)) {
                String target = strOrEmpty(modelName).strip();
                if (target.isEmpty()) {
                    return fail(channel, ws, reqId, "model name is required", "BAD_REQUEST");
                }
                try {
                    Config.ensureDefaultsListInConfig();
                    List<Map<String, Object>> defaults = Config.getDefaultModels(Config.getConfig());
                    int foundIdx = -1;
                    for (int i = 0; i < defaults.size(); i++) {
                        Map<String, Object> mcc = asMap(defaults.get(i).get("model_client_config"));
                        if (target.equals(strOrEmpty(mcc.get("model_name")))) {
                            foundIdx = i;
                            break;
                        }
                    }
                    if (foundIdx < 0) {
                        return fail(channel, ws, reqId, "model not found: " + target, "NOT_FOUND");
                    }
                    if (foundIdx > 0) {
                        Map<String, Object> found = defaults.remove(foundIdx);
                        defaults.add(0, found);
                        Config.updateDefaultModelsInConfig(defaults);
                    }
                    return ok(channel, ws, reqId, Map.of("ok", true, "model", target));
                } catch (Exception e) {
                    LOG.warn("[command.model] switch failed: {}", e.getMessage());
                    return fail(channel, ws, reqId, e.getMessage(), "INTERNAL_ERROR");
                }
            } else if ("list".equals(action)) {
                try {
                    List<String> names = Config.getModelNames();
                    return ok(channel, ws, reqId, Map.of("models", names));
                } catch (Exception e) {
                    return fail(channel, ws, reqId, e.getMessage(), "INTERNAL_ERROR");
                }
            } else if ("validate".equals(action)) {
                LOG.warn("[command.model] validate not yet implemented (depends on llm.Model)");
                return fail(channel, ws, reqId, "model validate not yet implemented", "INTERNAL_ERROR");
            } else {
                return fail(channel, ws, reqId, "unknown action: " + action, "BAD_REQUEST");
            }
        });
    }

    // Memory

    private static void registerMemoryHandlers(TuiChannel channel, CliHandlersBindParams bind, String path) {
        String[] memoryMethods = {"memory.list", "memory.edit", "memory.status", "memory.toggle", "memory.open"};
        for (String method : memoryMethods) {
            channel.registerLocalHandler(path, method, (ws, reqId, params, sessionId) -> {
                LOG.warn("[{}] not yet implemented (depends on memory_rpc)", method);
                return fail(channel, ws, reqId, method + " not yet implemented", "INTERNAL_ERROR");
            });
        }
    }

    // cron handlers
    private static void registerCronHandlers(TuiChannel channel, CliHandlersBindParams bind, String path) {
        Object cronRef = bind.getCronController();

        channel.registerLocalHandler(path, "cron.job.list", (ws, reqId, params, sessionId) -> {
            if (cronRef == null) return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
            if (cronRef instanceof com.openjiuwen.swarm.gateway.cron.CronController cc) {
                Map<String, Object> payload = new LinkedHashMap<>();
                return cc.listJobs().thenCompose(jobs -> {
                    payload.put("jobs", jobs);
                    return ok(channel, ws, reqId, payload);
                }).exceptionally(ex -> {
                    fail(channel, ws, reqId, ex.getMessage(), "INTERNAL_ERROR");
                    return null;
                });
            }
            return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
        });

        channel.registerLocalHandler(path, "cron.job.meta", (ws, reqId, params, sessionId) -> {
            if (cronRef == null) return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
            try {
                return ok(channel, ws, reqId, com.openjiuwen.swarm.gateway.cron.CronJob.cronJobMetadata());
            } catch (Exception e) {
                LOG.warn("[cron.job.meta] {}", e.getMessage());
                return fail(channel, ws, reqId, e.getMessage(), "INTERNAL_ERROR");
            }
        });

        channel.registerLocalHandler(path, "cron.job.get", (ws, reqId, params, sessionId) -> {
            if (cronRef == null) return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
            if (!(params instanceof Map<?, ?> pm)) return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            String jobId = strOrEmpty(pm.get("id")).strip();
            if (jobId.isEmpty()) return fail(channel, ws, reqId, "id is required", "BAD_REQUEST");
            if (cronRef instanceof com.openjiuwen.swarm.gateway.cron.CronController cc) {
                return cc.getJob(jobId).thenCompose(job -> {
                    if (job == null) return fail(channel, ws, reqId, "job not found", "NOT_FOUND");
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("job", job);
                    return ok(channel, ws, reqId, payload);
                }).exceptionally(ex -> {
                    fail(channel, ws, reqId, ex.getMessage(), "INTERNAL_ERROR");
                    return null;
                });
            }
            return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
        });

        channel.registerLocalHandler(path, "cron.job.create", (ws, reqId, params, sessionId) -> {
            if (cronRef == null) return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
            if (!(params instanceof Map<?, ?>)) return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            @SuppressWarnings("unchecked")
            Map<String, Object> jobParams = new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) params);
            if (sessionId != null && !sessionId.isEmpty()) jobParams.put("session_id", sessionId);
            if (cronRef instanceof com.openjiuwen.swarm.gateway.cron.CronController cc) {
                return cc.createJob(jobParams).thenCompose(job -> {
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("job", job);
                    return ok(channel, ws, reqId, payload);
                }).exceptionally(ex -> {
                    fail(channel, ws, reqId, ex.getMessage(), "BAD_REQUEST");
                    return null;
                });
            }
            return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
        });

        channel.registerLocalHandler(path, "cron.job.update", (ws, reqId, params, sessionId) -> {
            if (cronRef == null) return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
            if (!(params instanceof Map<?, ?> pm)) return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            String jobId = strOrEmpty(pm.get("id")).strip();
            if (jobId.isEmpty()) return fail(channel, ws, reqId, "id is required", "BAD_REQUEST");
            Object patchObj = pm.get("patch");
            if (!(patchObj instanceof Map<?, ?>)) return fail(channel, ws, reqId, "patch must be object", "BAD_REQUEST");
            @SuppressWarnings("unchecked")
            Map<String, Object> patch = new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) patchObj);
            if (cronRef instanceof com.openjiuwen.swarm.gateway.cron.CronController cc) {
                return cc.updateJob(jobId, patch).thenCompose(job -> {
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("job", job);
                    return ok(channel, ws, reqId, payload);
                }).exceptionally(ex -> {
                    String msg = ex.getMessage();
                    if (msg != null && msg.contains("job not found"))
                        fail(channel, ws, reqId, "job not found", "NOT_FOUND");
                    else {
                        LOG.warn("[cron.job.update] {}", msg);
                        fail(channel, ws, reqId, msg, "BAD_REQUEST");
                    }
                    return null;
                });
            }
            return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
        });

        channel.registerLocalHandler(path, "cron.job.delete", (ws, reqId, params, sessionId) -> {
            if (cronRef == null) return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
            if (!(params instanceof Map<?, ?> pm)) return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            String jobId = strOrEmpty(pm.get("id")).strip();
            if (jobId.isEmpty()) return fail(channel, ws, reqId, "id is required", "BAD_REQUEST");
            if (cronRef instanceof com.openjiuwen.swarm.gateway.cron.CronController cc) {
                return cc.deleteJob(jobId).thenCompose(deleted -> {
                    if (!deleted) return fail(channel, ws, reqId, "job not found", "NOT_FOUND");
                    return ok(channel, ws, reqId, Map.of("deleted", true));
                }).exceptionally(ex -> {
                    fail(channel, ws, reqId, ex.getMessage(), "INTERNAL_ERROR");
                    return null;
                });
            }
            return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
        });

        channel.registerLocalHandler(path, "cron.job.toggle", (ws, reqId, params, sessionId) -> {
            if (cronRef == null) return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
            if (!(params instanceof Map<?, ?> pm)) return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            String jobId = strOrEmpty(pm.get("id")).strip();
            if (jobId.isEmpty()) return fail(channel, ws, reqId, "id is required", "BAD_REQUEST");
            if (pm.get("enabled") == null) return fail(channel, ws, reqId, "enabled is required", "BAD_REQUEST");
            boolean enabled = boolOr(pm.get("enabled"), false);
            if (cronRef instanceof com.openjiuwen.swarm.gateway.cron.CronController cc) {
                return cc.toggleJob(jobId, enabled).thenCompose(job -> {
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("job", job);
                    return ok(channel, ws, reqId, payload);
                }).exceptionally(ex -> {
                    String msg = ex.getMessage();
                    if (msg != null && msg.contains("not found"))
                        fail(channel, ws, reqId, "job not found", "NOT_FOUND");
                    else {
                        LOG.warn("[cron.job.toggle] {}", msg);
                        fail(channel, ws, reqId, msg, "INTERNAL_ERROR");
                    }
                    return null;
                });
            }
            return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
        });

        channel.registerLocalHandler(path, "cron.job.preview", (ws, reqId, params, sessionId) -> {
            if (cronRef == null) return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
            if (!(params instanceof Map<?, ?> pm)) return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            String jobId = strOrEmpty(pm.get("id")).strip();
            if (jobId.isEmpty()) return fail(channel, ws, reqId, "id is required", "BAD_REQUEST");
            int count = intOr(pm.get("count"), 5);
            if (cronRef instanceof com.openjiuwen.swarm.gateway.cron.CronController cc) {
                return cc.previewJob(jobId, count).thenCompose(nextRuns -> {
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("next", nextRuns);
                    return ok(channel, ws, reqId, payload);
                }).exceptionally(ex -> {
                    String msg = ex.getMessage();
                    if (msg != null && msg.contains("not found"))
                        fail(channel, ws, reqId, "job not found", "NOT_FOUND");
                    else {
                        LOG.warn("[cron.job.preview] {}", msg);
                        fail(channel, ws, reqId, msg, "BAD_REQUEST");
                    }
                    return null;
                });
            }
            return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
        });

        channel.registerLocalHandler(path, "cron.job.run_now", (ws, reqId, params, sessionId) -> {
            if (cronRef == null) return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
            if (!(params instanceof Map<?, ?> pm)) return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            String jobId = strOrEmpty(pm.get("id")).strip();
            if (jobId.isEmpty()) return fail(channel, ws, reqId, "id is required", "BAD_REQUEST");
            if (cronRef instanceof com.openjiuwen.swarm.gateway.cron.CronController cc) {
                return cc.getJob(jobId).thenCompose(job -> {
                    if (job == null) return fail(channel, ws, reqId, "job not found", "NOT_FOUND");
                    return cc.runNowInfo(jobId).thenCompose(runInfo -> {
                        Map<String, Object> payload = new LinkedHashMap<>();
                        payload.put("accepted", true);
                        payload.put("run_id", runInfo.getOrDefault("run_id", ""));
                        payload.put("session_id", runInfo.getOrDefault("session_id", ""));
                        return ok(channel, ws, reqId, payload);
                    });
                }).exceptionally(ex -> {
                    String msg = ex.getMessage();
                    if (msg != null && msg.contains("not found"))
                        fail(channel, ws, reqId, "job not found", "NOT_FOUND");
                    else {
                        LOG.warn("[cron.job.run_now] {}", msg);
                        fail(channel, ws, reqId, msg, "INTERNAL_ERROR");
                    }
                    return null;
                });
            }
            return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
        });
    }

    // hooks handlers
    private static void registerHooksHandlers(TuiChannel channel, CliHandlersBindParams bind, String path) {
        channel.registerLocalHandler(path, "hooks.list", (ws, reqId, params, sessionId) -> {
            try {
                com.openjiuwen.swarm.common.HooksConfig.Config hooksConfig =
                        com.openjiuwen.swarm.common.HooksConfig.loadHooksConfig();
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("events", hooksConfig.getEventSummary());
                payload.put("disable_all_hooks", hooksConfig.disableAllHooks());
                payload.put("source", "config.yaml");
                return ok(channel, ws, reqId, payload);
            } catch (Exception e) {
                LOG.warn("[hooks.list] {}", e.getMessage());
                return fail(channel, ws, reqId, e.getMessage(), "INTERNAL_ERROR");
            }
        });
    }

    // Third-party agents

    private static void registerThirdAgentHandlers(TuiChannel channel, CliHandlersBindParams bind, String path) {
        // 3rdagent.list
        channel.registerLocalHandler(path, "3rdagent.list", (ws, reqId, params, sessionId) -> {
            LOG.warn("[3rdagent.list] not yet implemented (depends on third_agent)");
            return fail(channel, ws, reqId, "3rdagent.list not yet implemented", "INTERNAL_ERROR");
        });

        // 3rdagent.switch
        channel.registerLocalHandler(path, "3rdagent.switch", (ws, reqId, params, sessionId) -> {
            LOG.warn("[3rdagent.switch] not yet implemented (depends on third_agent)");
            return fail(channel, ws, reqId, "3rdagent.switch not yet implemented", "INTERNAL_ERROR");
        });
    }

    // HarmonyOS

    private static void registerHarmonyosHandlers(TuiChannel channel, CliHandlersBindParams bind, String path) {
        channel.registerLocalHandler(path, "harmonyos.dev_init", (ws, reqId, params, sessionId) -> {
            if (!(params instanceof Map<?, ?>)) params = Map.of();
            @SuppressWarnings("unchecked")
            Map<String, Object> initParams = new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) params);
            return HarmonyosDev.runHarmonyosDevInit(initParams)
                    .thenCompose(result -> ok(channel, ws, reqId, result))
                    .exceptionally(ex -> {
                        fail(channel, ws, reqId, ex.getMessage(), "INTERNAL_ERROR");
                        return null;
                    });
        });

        channel.registerLocalHandler(path, "harmonyos.dev_init_cancel", (ws, reqId, params, sessionId) -> {
            // Just ack — process termination happens via Process.destroyForcibly in runCommand timeout
            return ok(channel, ws, reqId, Map.of("cancelled", true));
        });

        channel.registerLocalHandler(path, "harmonyos.project_init", (ws, reqId, params, sessionId) -> {
            if (!(params instanceof Map<?, ?>)) params = Map.of();
            @SuppressWarnings("unchecked")
            Map<String, Object> initParams = new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) params);
            return HarmonyosDev.runHarmonyosProjectInit(initParams)
                    .thenCompose(result -> ok(channel, ws, reqId, result))
                    .exceptionally(ex -> {
                        fail(channel, ws, reqId, ex.getMessage(), "INTERNAL_ERROR");
                        return null;
                    });
        });
    }

    // misc TUI handlers
    private static void registerTuiMiscHandlers(TuiChannel channel, CliHandlersBindParams bind, String path) {
        // tui.disconnect — request disconnect (Python _tui_disconnect_request)
        channel.registerLocalHandler(path, "tui.disconnect", (ws, reqId, params, sessionId) -> {
            // Just ack; actual ws disconnect happens on the ws layer
            return ok(channel, ws, reqId, Map.of("accepted", true));
        });

        channel.registerLocalHandler(path, "chat.swarmflow_reply", (ws, reqId, params, sessionId) -> {
            // Forwarded to agent; just ack locally
            return ok(channel, ws, reqId, Map.of("accepted", true, "session_id", sessionId));
        });

        channel.registerLocalHandler(path, "command.rewind_compact", (ws, reqId, params, sessionId) -> {
            LOG.warn("[command.rewind_compact] not yet implemented (depends on session_ops_service)");
            return fail(channel, ws, reqId, "command.rewind_compact not yet implemented", "INTERNAL_ERROR");
        });

        channel.registerLocalHandler(path, "session.rebind_project", (ws, reqId, params, sessionId) -> {
            LOG.warn("[session.rebind_project] not yet implemented (depends on server.runtime.session)");
            return fail(channel, ws, reqId, "session.rebind_project not yet implemented", "INTERNAL_ERROR");
        });

        channel.registerLocalHandler(path, "session.color_set", (ws, reqId, params, sessionId) -> {
            LOG.warn("[session.color_set] not yet implemented (depends on server.runtime.session)");
            return fail(channel, ws, reqId, "session.color_set not yet implemented", "INTERNAL_ERROR");
        });

        channel.registerLocalHandler(path, "session.preview", (ws, reqId, params, sessionId) -> {
            LOG.warn("[session.preview] not yet implemented (depends on server.runtime.session)");
            return fail(channel, ws, reqId, "session.preview not yet implemented", "INTERNAL_ERROR");
        });
    }

    // route binding
    /**
     * Build the TUI route binding (mirrors Python's {@code build_cli_route_binding}).
     *
     * @param bind the route bind params
     * @return a {@link GatewayRouteBinding} with install + disconnect hooks
     * @since 0.2.0
     */
    public static GatewayRouteBinding buildCliRouteBinding(CliRouteBindParams bind) {
        GatewayRouteBinding binding = new GatewayRouteBinding(bind.getPath(), bind.getChannelId());
        binding.setForwardMethods(CLI_FORWARD_REQ_METHODS);
        binding.setForwardNoLocalHandlerMethods(CLI_FORWARD_NO_LOCAL_HANDLER_METHODS);

        // install hook: register all handlers onto the owning gateway/channel
        binding.setInstall(channel -> {
            TuiChannel tuiChannel = (TuiChannel) channel;
            registerCliHandlers(new CliHandlersBindParams(
                    tuiChannel,
                    bind.getAgentClient(),
                    bind.getMessageHandler(),
                    bind.getThirdAgent(),
                    bind.getOnConfigSaved(),
                    bind.getPath(),
                    bind.getCronController()));
        });

        // disconnect hook: cancel stale agent sessions
        binding.setDisconnectHandler(rb -> {
            Object mh = bind.getMessageHandler();
            if (mh == null) return;
            LOG.debug("[tui_disconnect] cancel stale sessions (stub: depends on message_handler)");
        });

        return binding;
    }

    // util
    private static void putIfNonEmpty(Map<String, Object> map, String key, Object value) {
        if (value != null && !strOrEmpty(value).isEmpty()) {
            map.put(key, value);
        }
    }
}
