/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.web;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BiFunction;

import org.eclipse.jetty.websocket.api.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.KvCacheAffinityConfig;
import com.openjiuwen.swarm.common.ModelConfiguration;
import com.openjiuwen.swarm.common.ModelConfiguration.ModelProfile;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.common.SwarmException;
import com.openjiuwen.swarm.common.Version;
import com.openjiuwen.swarm.common.WorkMode;
import com.openjiuwen.swarm.common.project.ProjectCreateResult;
import com.openjiuwen.swarm.common.project.ProjectGitException;
import com.openjiuwen.swarm.common.project.ProjectGitInspector;
import com.openjiuwen.swarm.common.project.ProjectGitStatus;
import com.openjiuwen.swarm.common.project.ProjectGitService;
import com.openjiuwen.swarm.common.project.ProjectDiffService;
import com.openjiuwen.swarm.common.project.ProjectMetadata;
import com.openjiuwen.swarm.common.project.ProjectStore;
import com.openjiuwen.swarm.common.project.ProjectStoreException;
import com.openjiuwen.swarm.common.session.SessionCreateRequest;
import com.openjiuwen.swarm.common.session.SessionCreateResult;
import com.openjiuwen.swarm.common.session.SessionMetadata;
import com.openjiuwen.swarm.common.session.SessionPage;
import com.openjiuwen.swarm.common.session.SessionStore;
import com.openjiuwen.swarm.common.schema.EventType;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.ReqMethod;
import com.openjiuwen.swarm.gateway.channel_manager.BaseChannel;
import com.openjiuwen.swarm.gateway.channel_manager.web.WorkspaceDirectoryService.DirectoryAccessException;
import com.openjiuwen.swarm.gateway.cron.CronController;
import com.openjiuwen.swarm.gateway.heartbeat.GatewayHeartbeatService;
import com.openjiuwen.swarm.gateway.routing.AgentServerClient;
import com.openjiuwen.swarm.gateway.routing.WebSocketAgentServerClient;

/**
 * Registers the Gateway-owned RPC methods used by the web and TUI clients.
 *
 * <p>Session methods share the persistent {@link SessionStore}; cron methods delegate to
 * {@link CronController}. Requests executed by AgentServer are routed by the Gateway before
 * this registry is consulted.
 *
 * @since 0.2.0
 */
public final class WebHandlers {

    private static final Logger LOG = LoggerFactory.getLogger(WebHandlers.class);
    private static final ProjectGitService PROJECT_GIT = new ProjectGitService();
    private static final ProjectDiffService PROJECT_DIFF = new ProjectDiffService();

    /** Env-var keys mapped to frontend config parameter keys (mirrors Python {@code _CONFIG_SET_ENV_MAP}). */
    private static final Map<String, String> CONFIG_SET_ENV_MAP = Map.ofEntries(
            Map.entry("api_base", "LLM_API_BASE"),
            Map.entry("api_key", "LLM_API_KEY"),
            Map.entry("model_name", "LLM_MODEL_NAME"),
            Map.entry("model_provider", "LLM_PROVIDER"),
            Map.entry("second_api_base", "SECOND_API_BASE"),
            Map.entry("second_api_key", "SECOND_API_KEY"),
            Map.entry("second_model_name", "SECOND_MODEL_NAME"),
            Map.entry("second_model_provider", "SECOND_MODEL_PROVIDER"),
            Map.entry("deep_thinking_api_base", "DEEP_THINKING_API_BASE"),
            Map.entry("deep_thinking_api_key", "DEEP_THINKING_API_KEY"),
            Map.entry("deep_thinking_model_name", "DEEP_THINKING_MODEL_NAME"),
            Map.entry("deep_thinking_model_provider", "DEEP_THINKING_MODEL_PROVIDER"),
            Map.entry("free_search_ddg_enabled", "FREE_SEARCH_DDG_ENABLED"),
            Map.entry("free_search_bing_enabled", "FREE_SEARCH_BING_ENABLED"),
            Map.entry("skill_create", "SKILL_CREATE"),
            Map.entry("evolution_auto_scan", "EVOLUTION_AUTO_SCAN")
    );

    /**
     * Media-generation frontend keys mapped to their environment names
     * (mirrors the Python {@code CONFIG_SET_ENV_MAP} video_gen/visual_gen
     * entries). For these keys the environment wins over the persisted
     * config.yaml value, matching the designer media-configuration precedence.
     */
    private static final Map<String, String> MEDIA_GENERATION_ENV_MAP = Map.ofEntries(
            Map.entry("video_gen_provider", "VIDEO_GEN_PROVIDER"),
            Map.entry("video_gen_protocol", "VIDEO_GEN_PROTOCOL"),
            Map.entry("video_gen_api_base", "VIDEO_GEN_API_BASE"),
            Map.entry("video_gen_api_key", "VIDEO_GEN_API_KEY"),
            Map.entry("video_gen_model", "VIDEO_GEN_MODEL_NAME"),
            Map.entry("video_gen_context_window_tokens", "VIDEO_GEN_CONTEXT_WINDOW_TOKENS"),
            Map.entry("video_gen_enabled", "VIDEO_GEN_ENABLED"),
            Map.entry("visual_gen_provider", "VISUAL_GEN_PROVIDER"),
            Map.entry("visual_gen_protocol", "VISUAL_GEN_PROTOCOL"),
            Map.entry("visual_gen_api_base", "VISUAL_GEN_API_BASE"),
            Map.entry("visual_gen_api_key", "VISUAL_GEN_API_KEY"),
            Map.entry("visual_gen_model", "VISUAL_GEN_MODEL_NAME"),
            Map.entry("visual_gen_context_window_tokens", "VISUAL_GEN_CONTEXT_WINDOW_TOKENS"),
            Map.entry("visual_gen_enabled", "VISUAL_GEN_ENABLED")
    );

    private WebHandlers() {
    }

    // bind params
    /**
     * Named bundle of dependencies for {@link #register}, avoiding long positional lists.
     *
     * <p>Mirrors Python's {@code WebHandlersBindParams} dataclass.
     *
     * @since 0.2.0
     */
    public static final class WebHandlersBindParams {
        private final WebChannel channel;
        private final AgentServerClient agentClient;
        private final Object messageHandler;
        private final Object channelManager;
        private final Object onConfigSaved;
        private final GatewayHeartbeatService heartbeatService;
        private final CronController cronController;
        private final Object updaterService;
        private final SessionStore sessionStore;
        private final ModelProbe modelProbe;
        private final ProjectStore projectStore;
        private final WorkspaceDirectoryService directoryService;
        private final ProjectDiffService projectDiffService;

        /**
         * @param channel           the web channel to register handlers on
         * @param agentClient       agent server client (nullable)
         * @param messageHandler    message handler (nullable)
         * @param channelManager    channel manager (nullable)
         * @param onConfigSaved     config-saved callback (nullable)
         * @param heartbeatService  heartbeat service (nullable)
         * @param cronController    cron controller (nullable)
         * @param updaterService    updater service (nullable)
         */
        public WebHandlersBindParams(WebChannel channel, AgentServerClient agentClient,
                Object messageHandler, Object channelManager, Object onConfigSaved,
                GatewayHeartbeatService heartbeatService, CronController cronController,
                Object updaterService) {
            this(channel, agentClient, messageHandler, channelManager, onConfigSaved,
                    heartbeatService, cronController, updaterService, null, ModelProbe.agentCore());
        }

        /** Complete constructor including the shared persistent session store. */
        public WebHandlersBindParams(WebChannel channel, AgentServerClient agentClient,
                Object messageHandler, Object channelManager, Object onConfigSaved,
                GatewayHeartbeatService heartbeatService, CronController cronController,
                Object updaterService, SessionStore sessionStore) {
            this.channel = channel;
            this.agentClient = agentClient;
            this.messageHandler = messageHandler;
            this.channelManager = channelManager;
            this.onConfigSaved = onConfigSaved;
            this.heartbeatService = heartbeatService;
            this.cronController = cronController;
            this.updaterService = updaterService;
            this.sessionStore = sessionStore;
            this.modelProbe = ModelProbe.agentCore();
            this.projectStore = null;
            this.directoryService = new WorkspaceDirectoryService();
            this.projectDiffService = PROJECT_DIFF;
        }

        /** Complete constructor allowing an embedded runtime or test to provide a model probe. */
        public WebHandlersBindParams(WebChannel channel, AgentServerClient agentClient,
                Object messageHandler, Object channelManager, Object onConfigSaved,
                GatewayHeartbeatService heartbeatService, CronController cronController,
                Object updaterService, SessionStore sessionStore, ModelProbe modelProbe) {
            this.channel = channel;
            this.agentClient = agentClient;
            this.messageHandler = messageHandler;
            this.channelManager = channelManager;
            this.onConfigSaved = onConfigSaved;
            this.heartbeatService = heartbeatService;
            this.cronController = cronController;
            this.updaterService = updaterService;
            this.sessionStore = sessionStore;
            this.modelProbe = modelProbe == null ? ModelProbe.agentCore() : modelProbe;
            this.projectStore = null;
            this.directoryService = new WorkspaceDirectoryService();
            this.projectDiffService = PROJECT_DIFF;
        }

        /** Complete constructor including shared session and project persistence. */
        public WebHandlersBindParams(WebChannel channel, AgentServerClient agentClient,
                Object messageHandler, Object channelManager, Object onConfigSaved,
                GatewayHeartbeatService heartbeatService, CronController cronController,
                Object updaterService, SessionStore sessionStore, ModelProbe modelProbe,
                ProjectStore projectStore) {
            this(channel, agentClient, messageHandler, channelManager, onConfigSaved, heartbeatService,
                    cronController, updaterService, sessionStore, modelProbe, projectStore,
                    new WorkspaceDirectoryService(), PROJECT_DIFF);
        }

        /** Complete constructor including an explicit safe directory service. */
        public WebHandlersBindParams(WebChannel channel, AgentServerClient agentClient,
                Object messageHandler, Object channelManager, Object onConfigSaved,
                GatewayHeartbeatService heartbeatService, CronController cronController,
                Object updaterService, SessionStore sessionStore, ModelProbe modelProbe,
                ProjectStore projectStore, WorkspaceDirectoryService directoryService) {
            this(channel, agentClient, messageHandler, channelManager, onConfigSaved, heartbeatService,
                    cronController, updaterService, sessionStore, modelProbe, projectStore, directoryService,
                    PROJECT_DIFF);
        }

        /** Complete constructor including an explicit Git turn-diff store. */
        public WebHandlersBindParams(WebChannel channel, AgentServerClient agentClient,
                Object messageHandler, Object channelManager, Object onConfigSaved,
                GatewayHeartbeatService heartbeatService, CronController cronController,
                Object updaterService, SessionStore sessionStore, ModelProbe modelProbe,
                ProjectStore projectStore, WorkspaceDirectoryService directoryService,
                ProjectDiffService projectDiffService) {
            this.channel = channel;
            this.agentClient = agentClient;
            this.messageHandler = messageHandler;
            this.channelManager = channelManager;
            this.onConfigSaved = onConfigSaved;
            this.heartbeatService = heartbeatService;
            this.cronController = cronController;
            this.updaterService = updaterService;
            this.sessionStore = sessionStore;
            this.modelProbe = modelProbe == null ? ModelProbe.agentCore() : modelProbe;
            this.projectStore = projectStore;
            this.directoryService = directoryService == null ? new WorkspaceDirectoryService() : directoryService;
            this.projectDiffService = projectDiffService == null ? PROJECT_DIFF : projectDiffService;
        }

        /** @return the web channel */
        public WebChannel getChannel() { return channel; }
        /** @return the agent server client (nullable) */
        public AgentServerClient getAgentClient() { return agentClient; }
        /** @return the message handler (nullable) */
        public Object getMessageHandler() { return messageHandler; }
        /** @return the channel manager (nullable) */
        public Object getChannelManager() { return channelManager; }
        /** @return the config-saved callback (nullable) */
        public Object getOnConfigSaved() { return onConfigSaved; }
        /** @return the heartbeat service (nullable) */
        public GatewayHeartbeatService getHeartbeatService() { return heartbeatService; }
        /** @return the cron controller (nullable) */
        public CronController getCronController() { return cronController; }
        /** @return the updater service (nullable) */
        public Object getUpdaterService() { return updaterService; }
        /** @return shared session store (nullable for legacy embeddings) */
        public SessionStore getSessionStore() { return sessionStore; }
        /** @return model connectivity probe */
        public ModelProbe getModelProbe() { return modelProbe; }
        /** @return shared project store (nullable for legacy embeddings) */
        public ProjectStore getProjectStore() { return projectStore; }
        /** @return safe server-side directory browser */
        public WorkspaceDirectoryService getDirectoryService() { return directoryService; }
        /** @return persistent Code-turn diff store */
        public ProjectDiffService getProjectDiffService() { return projectDiffService; }
    }

    // registration
    /**
     * Register all web RPC handlers onto the channel.
     *
     * @param bind the bind params
     * @since 0.2.0
     */
    public static void register(WebHandlersBindParams bind) {
        WebChannel channel = bind.getChannel();
        channel.configureGitEndpoint(bind.getProjectStore(), bind.getSessionStore(), bind.getProjectDiffService());
        registerConfigHandlers(channel, bind);
        registerChannelHandlers(channel, bind);
        registerSessionHandlers(channel, bind);
        registerPathHandlers(channel, bind);
        registerMemoryHandlers(channel, bind);
        registerChatHandlers(channel, bind);
        registerHistoryHandlers(channel, bind);
        registerLocaleHandlers(channel, bind);
        registerUpdaterHandlers(channel, bind);
        registerHeartbeatHandlers(channel, bind);
        registerFeishuChannelHandlers(channel, bind);
        registerWechatChannelHandlers(channel, bind);
        registerCronHandlers(channel, bind);
        registerPermissionsHandlers(channel, bind);
        registerMemoryForbiddenHandlers(channel, bind);
        registerHarnessHandlers(channel, bind);
        registerProjectHandlers(channel, bind);
        registerProjectGitHandlers(channel, bind);
        registerOpenaiAccountHandlers(channel, bind);
        registerExternalCliHandlers(channel, bind);
        registerMediaDocumentHandlers(channel, bind);
        registerHooksHandlers(channel, bind);
        registerOnConnect(channel, bind);
    }

    // helpers
    private static Object resolve(Object ref) {
        return resolve(ref, "value");
    }

    private static Object resolve(Object ref, String key) {
        if (ref instanceof Map<?, ?> m) {
            return m.get(key);
        }
        return ref;
    }

    private static String strOrEmpty(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static String strOrNull(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String strOrDefault(Object value, String fallback) {
        String normalized = strOrEmpty(value).strip();
        return normalized.isEmpty() ? fallback : normalized;
    }

    private static double numberOr(Object value, double fallback) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        try {
            return Double.parseDouble(strOrEmpty(value));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static boolean boolOr(Object value, boolean fallback) {
        if (value == null) {
            return fallback;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s) {
            if (s.equalsIgnoreCase("true") || s.equals("1") || s.equalsIgnoreCase("yes")) {
                return true;
            }
            if (s.equalsIgnoreCase("false") || s.equals("0") || s.equalsIgnoreCase("no")) {
                return false;
            }
        }
        if (value instanceof Number n) {
            return n.intValue() != 0;
        }
        return fallback;
    }

    private static boolean strictBoolean(Map<String, Object> params, String key, boolean fallback) {
        if (!params.containsKey(key)) {
            return fallback;
        }
        Object value = params.get(key);
        if (value instanceof Boolean flag) {
            return flag;
        }
        throw new ProjectGitException("BAD_REQUEST", key + " must be a JSON boolean");
    }

    private static String optionalString(Map<String, Object> params, String key) {
        if (!params.containsKey(key) || params.get(key) == null) {
            return null;
        }
        Object value = params.get(key);
        if (!(value instanceof String text)) {
            throw new ProjectGitException("BAD_REQUEST", key + " must be a string");
        }
        return text.strip().isEmpty() ? null : text.strip();
    }

    private static List<String> strictStringList(Object raw, String field) {
        if (!(raw instanceof List<?> values)) {
            throw new ProjectGitException("BAD_REQUEST", field + " must be an array of strings");
        }
        if (values.isEmpty()) {
            throw new ProjectGitException("BAD_REQUEST", field + " must not be empty");
        }
        List<String> result = new ArrayList<>();
        for (Object value : values) {
            if (!(value instanceof String text) || text.isBlank()) {
                throw new ProjectGitException("BAD_REQUEST", field + " must contain only non-empty strings");
            }
            result.add(text.strip());
        }
        return List.copyOf(result);
    }

    private static int intOr(Object value, int fallback) {
        if (value == null) {
            return fallback;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(value).strip());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** Generate a session id consistent with the frontend: hex ms timestamp + 6 hex random. */
    static String makeSessionId() {
        String ts = Long.toHexString(System.currentTimeMillis());
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 6);
        return "sess_" + ts + "_" + suffix;
    }

    private static CompletableFuture<Void> ok(WebChannel channel, Session ws, String reqId, Map<String, Object> payload) {
        return channel.sendResponse(ws, reqId, true, payload, null, null);
    }

    private static CompletableFuture<Void> fail(WebChannel channel, Session ws, String reqId, String error, String code) {
        return channel.sendResponse(ws, reqId, false, null, error, code);
    }

    // config handlers
    private static void registerConfigHandlers(WebChannel channel, WebHandlersBindParams bind) {
        channel.registerMethod("config.get", (ws, reqId, params, sessionId) -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : CONFIG_SET_ENV_MAP.entrySet()) {
                String envValue = System.getenv(entry.getValue());
                if (entry.getKey().contains("api_key")) {
                    payload.put(entry.getKey(), envValue != null && !envValue.isBlank() ? "********" : "");
                } else {
                    payload.put(entry.getKey(), envValue != null ? envValue : "");
                }
            }
            ModelProfile activeModel = ModelConfiguration.active().orElse(null);
            if (activeModel != null) {
                payload.put("api_base", activeModel.apiBase());
                payload.put("api_key", activeModel.apiKey().isBlank() ? "" : ModelConfiguration.MASKED_SECRET);
                payload.put("model_name", activeModel.modelName());
                payload.put("model_provider", activeModel.provider());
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
                payload.put("kv_cache_affinity_enabled",
                        KvCacheAffinityConfig.isAffinityEnabled(raw) ? "true" : "false");
                Map<String, Object> perm = asMap(raw.get("permissions"));
                payload.put("permissions_enabled", boolOr(perm.get("enabled"), true) ? "true" : "false");
                payload.put("permissions_profile", boolOr(perm.get("enabled"), true) ? "default" : "full_access");
                Map<String, Object> evolution = asMap(react.get("evolution"));
                String skillCreateEnv = System.getenv("SKILL_CREATE");
                if (skillCreateEnv != null) {
                    payload.put("skill_create", boolOr(skillCreateEnv, false) ? "true" : "false");
                } else {
                    payload.put("skill_create", boolOr(evolution.get("skill_create"), false) ? "true" : "false");
                }
                String autoScanEnv = System.getenv("EVOLUTION_AUTO_SCAN");
                if (autoScanEnv != null) {
                    payload.put("evolution_auto_scan", boolOr(autoScanEnv, false) ? "true" : "false");
                } else {
                    payload.put("evolution_auto_scan", boolOr(evolution.get("auto_scan"), false) ? "true" : "false");
                }
                Map<String, Object> memory = asMap(raw.get("memory"));
                Map<String, Object> forbidden = asMap(memory.get("forbidden_memory_definition"));
                payload.put("memory_forbidden_enabled", boolOr(forbidden.get("enabled"), false) ? "true" : "false");
                Map<String, Object> memDesc = asMap(forbidden.get("description"));
                Map<String, Object> trajectoryUi = asMap(raw.get("trajectory_ui"));
                payload.put("trajectory_ui_enabled", boolOr(trajectoryUi.get("enabled"), false) ? "true" : "false");
                String preferredLang = strOrEmpty(raw.get("preferred_language"));
                if (preferredLang.isEmpty()) {
                    preferredLang = "zh";
                }
                payload.put("memory_forbidden_description", strOrEmpty(memDesc.getOrDefault(preferredLang, memDesc.get("zh"))));
                if (!payload.containsKey("free_search_ddg_enabled")) {
                    payload.put("free_search_ddg_enabled", "false");
                }
                if (!payload.containsKey("free_search_bing_enabled")) {
                    payload.put("free_search_bing_enabled", "false");
                }
                for (Map.Entry<String, String> entry : MEDIA_GENERATION_ENV_MAP.entrySet()) {
                    String value = Config.mediaGenerationSetting(entry.getKey(), entry.getValue());
                    payload.put(entry.getKey(), entry.getKey().contains("api_key") && !value.isEmpty()
                            ? ModelConfiguration.MASKED_SECRET : value);
                }
            } catch (Exception e) {
                LOG.warn("[config.get] failed to load config: {}", e.getMessage());
                setIfAbsent(payload, "context_engine_enabled", "false");
                setIfAbsent(payload, "kv_cache_affinity_enabled", "false");
                setIfAbsent(payload, "permissions_enabled", "true");
                setIfAbsent(payload, "permissions_profile", "default");
                setIfAbsent(payload, "skill_create", "false");
                setIfAbsent(payload, "evolution_auto_scan", "false");
                setIfAbsent(payload, "memory_forbidden_enabled", "false");
                setIfAbsent(payload, "memory_forbidden_description", "");
                setIfAbsent(payload, "trajectory_ui_enabled", "false");
                setIfAbsent(payload, "free_search_ddg_enabled", "false");
                setIfAbsent(payload, "free_search_bing_enabled", "false");
                setIfAbsent(payload, "setup_guide_enabled", "true");
                for (String key : MEDIA_GENERATION_ENV_MAP.keySet()) {
                    setIfAbsent(payload, key, "");
                }
            }
            return ok(channel, ws, reqId, payload);
        });

        channel.registerMethod("config.set", (ws, reqId, params, sessionId) -> {
            if (!(params instanceof Map<?, ?> values)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            try {
                List<String> updated = applySupportedConfig(values);
                return ok(channel, ws, reqId, Map.of(
                        "updated", updated, "applied_without_restart", true));
            } catch (IllegalArgumentException error) {
                return fail(channel, ws, reqId, error.getMessage(), "BAD_REQUEST");
            } catch (RuntimeException error) {
                LOG.warn("[config.set] failed: {}", error.getMessage());
                return fail(channel, ws, reqId, "Failed to save configuration", "INTERNAL_ERROR");
            }
        });

        channel.registerMethod("config.validate_model", (ws, reqId, params, sessionId) -> {
            return validateModel(channel, bind, ws, reqId, params);
        });

        channel.registerMethod("models.list", (ws, reqId, params, sessionId) -> {
            List<ModelProfile> profiles = ModelConfiguration.profiles();
            List<Map<String, Object>> models = profiles.stream().map(ModelProfile::toPublicMap).toList();
            String activeModel = ModelConfiguration.active().map(ModelProfile::modelName).orElse("");
            return ok(channel, ws, reqId, Map.of("models", models, "active_model", activeModel));
        });

        // 0.2.7's model editor requires an explicit catalog, including reasoning capabilities.
        // Java currently supports custom OpenAI-compatible endpoints with provider-default sampling.
        channel.registerMethod("vendors.list", (ws, reqId, params, sessionId) -> {
            Map<String, Object> defaults = new LinkedHashMap<>();
            defaults.put("options", List.of());
            defaults.put("recommended", null);
            return ok(channel, ws, reqId, Map.of("vendors", Map.of(
                    "token_plan", List.of(), "coding_plan", List.of(), "custom_api", List.of(),
                    "reasoning", Map.of("protocol_defaults", Map.of("openai", defaults, "anthropic", defaults),
                            "model_fallbacks", List.of()))));
        });

        channel.registerMethod("models.replace_all", (ws, reqId, params, sessionId) -> {
            if (!(params instanceof Map<?, ?> values)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            try {
                int count = ModelConfiguration.replaceAll(values.get("models"));
                Config.updateSetupGuideEnabledInConfig(false);
                return ok(channel, ws, reqId, Map.of(
                        "models_count", count, "applied_without_restart", true));
            } catch (IllegalArgumentException error) {
                return fail(channel, ws, reqId, error.getMessage(), "BAD_REQUEST");
            } catch (RuntimeException error) {
                LOG.warn("[models.replace_all] failed: {}", error.getMessage());
                return fail(channel, ws, reqId, "Failed to save model configuration", "INTERNAL_ERROR");
            }
        });

        channel.registerMethod("models.validate", (ws, reqId, params, sessionId) -> {
            return validateModel(channel, bind, ws, reqId, params);
        });

        channel.registerMethod("config.save_all", (ws, reqId, params, sessionId) -> {
            if (!(params instanceof Map<?, ?> values)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            if (values.containsKey("agents") || values.containsKey("team")) {
                return fail(channel, ws, reqId,
                        "Agent and team configuration is not implemented in the text-chat MVP",
                        "MODE_NOT_IMPLEMENTED");
            }
            try {
                Map<?, ?> configValues = values.get("config") instanceof Map<?, ?> map ? map : Map.of();
                validateSupportedConfig(configValues);
                int count = -1;
                if (values.containsKey("models")) {
                    count = ModelConfiguration.replaceAll(values.get("models"));
                }
                List<String> updated = applySupportedConfig(configValues);
                if (count >= 0) {
                    Config.updateSetupGuideEnabledInConfig(false);
                    if (!updated.contains("setup_guide_enabled")) {
                        updated = new ArrayList<>(updated);
                        updated.add("setup_guide_enabled");
                    }
                }
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("updated", updated);
                result.put("models_count", count < 0 ? null : count);
                result.put("applied_without_restart", true);
                return ok(channel, ws, reqId, result);
            } catch (IllegalArgumentException error) {
                return fail(channel, ws, reqId, error.getMessage(), "BAD_REQUEST");
            } catch (RuntimeException error) {
                LOG.warn("[config.save_all] failed: {}", error.getMessage());
                return fail(channel, ws, reqId, "Failed to save configuration", "INTERNAL_ERROR");
            }
        });
    }

    private static CompletableFuture<Void> validateModel(WebChannel channel, WebHandlersBindParams bind,
            Session ws, String reqId, Object params) {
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
                bind.getModelProbe().validate(profile);
            } catch (Exception error) {
                throw new CompletionException(error);
            }
        }).handle((ignored, error) -> {
            if (error == null) {
                return ok(channel, ws, reqId, Map.of(
                        "valid", true, "model", profile.modelName(), "model_provider", profile.provider()));
            }
            return fail(channel, ws, reqId, safeModelError(error, profile), "LLM_ERROR");
        }).thenCompose(future -> future);
    }

    private static List<String> applySupportedConfig(Map<?, ?> values) {
        validateSupportedConfig(values);
        List<String> updated = new ArrayList<>();
        if (values.containsKey("setup_guide_enabled")) {
            Config.updateSetupGuideEnabledInConfig(boolOr(values.get("setup_guide_enabled"), true));
            updated.add("setup_guide_enabled");
        }
        if (values.containsKey("permissions_enabled")) {
            Config.updatePermissionsEnabledInConfig(boolOr(values.get("permissions_enabled"), true));
            updated.add("permissions_enabled");
        }
        if (values.containsKey("permissions_profile")) {
            Config.updatePermissionsEnabledInConfig(!"full_access".equals(values.get("permissions_profile")));
            updated.add("permissions_profile");
        }
        if (values.containsKey("kv_cache_affinity_enabled")) {
            Config.updateKvCacheAffinityEnabledInConfig(boolOr(values.get("kv_cache_affinity_enabled"), false));
            updated.add("kv_cache_affinity_enabled");
            validatePersistedKvCacheAffinityOrDisable();
        }
        if (values.containsKey("context_engine_enabled")) {
            Config.updateContextEngineEnabledInConfig(boolOr(values.get("context_engine_enabled"), false));
            updated.add("context_engine_enabled");
        }
        if (values.containsKey("trajectory_ui_enabled")) {
            Config.updateTrajectoryUiEnabledInConfig(boolOr(values.get("trajectory_ui_enabled"), false));
            updated.add("trajectory_ui_enabled");
        }
        Map<String, String> mediaValues = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : MEDIA_GENERATION_ENV_MAP.entrySet()) {
            String key = entry.getKey();
            if (!values.containsKey(key)) {
                continue;
            }
            String value = String.valueOf(values.get(key) == null ? "" : values.get(key)).strip();
            if (key.contains("api_key")
                    && (value.isEmpty() || ModelConfiguration.MASKED_SECRET.equals(value))) {
                // A blank or masked key keeps the persisted secret instead of overwriting it.
                updated.add(key);
                continue;
            }
            mediaValues.put(key, value);
        }
        if (!mediaValues.isEmpty()) {
            Config.updateMediaGenerationConfig(mediaValues);
            updated.addAll(mediaValues.keySet());
        }
        return updated;
    }

    /**
     * Fail-closed check after a KVC config write (mirrors Python
     * {@code validate_persisted_kv_cache_affinity}): an inconsistent persisted
     * state is disabled again and the save reports an internal error instead of
     * leaving a half-success state active.
     */
    private static void validatePersistedKvCacheAffinityOrDisable() {
        KvCacheAffinityConfig.AffinityValidationResult result =
                KvCacheAffinityConfig.validateAffinityInvariant(Config.getConfigRaw());
        if (!result.ok()) {
            Config.updateKvCacheAffinityEnabledInConfig(false);
            throw new IllegalStateException(
                    "KV cache affinity saved but not applied: " + String.join("; ", result.failures()));
        }
    }

    private static void validateSupportedConfig(Map<?, ?> values) {
        if (values.containsKey("permissions_profile")) {
            String profile = String.valueOf(values.get("permissions_profile"));
            if (!Set.of("default", "full_access").contains(profile)) {
                throw new IllegalArgumentException("Unsupported permissions profile; use default or full_access");
            }
            if (values.containsKey("permissions_enabled")
                    && boolOr(values.get("permissions_enabled"), true) != !"full_access".equals(profile)) {
                throw new IllegalArgumentException("Conflicting permissions settings");
            }
        }
        for (Object keyValue : values.keySet()) {
            String key = String.valueOf(keyValue);
            if (!"setup_guide_enabled".equals(key) && !"permissions_enabled".equals(key)
                    && !"permissions_profile".equals(key) && !"kv_cache_affinity_enabled".equals(key)
                    && !"context_engine_enabled".equals(key)
                    && !"trajectory_ui_enabled".equals(key)
                    && !Config.MEDIA_GENERATION_CONFIG_KEYS.contains(key)) {
                throw new IllegalArgumentException("Configuration key is not implemented in the text-chat MVP: " + key);
            }
        }
    }

    private static String safeModelError(Throwable error, ModelProfile profile) {
        Throwable cause = error;
        while (cause.getCause() != null && cause != cause.getCause()) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        if (message == null || message.isBlank()) {
            message = cause.getClass().getSimpleName();
        }
        if (!profile.apiKey().isBlank()) {
            message = message.replace(profile.apiKey(), "[REDACTED]");
        }
        message = message.replaceAll("(?i)Bearer\\s+[A-Za-z0-9._~+/-]+", "Bearer [REDACTED]");
        return message.length() <= 500 ? message : message.substring(0, 500);
    }

    // channel.* handlers
    private static void registerChannelHandlers(WebChannel channel, WebHandlersBindParams bind) {
        channel.registerMethod("channel.get", (ws, reqId, params, sessionId) -> {
            try {
                Map<String, Object> cfg = Config.getConfig();
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("channels", asMap(cfg.get("channels")));
                return ok(channel, ws, reqId, payload);
            } catch (Exception e) {
                LOG.error("[channel.get] {}", e.getMessage());
                return fail(channel, ws, reqId, e.getMessage(), "INTERNAL_ERROR");
            }
        });
    }

    // session handlers
    private static void registerSessionHandlers(WebChannel channel, WebHandlersBindParams bind) {
        channel.registerMethod("session.list", (ws, reqId, params, sessionId) -> {
            int limit = 20;
            int offset = 0;
            if (params instanceof Map<?, ?> pm) {
                limit = intOr(pm.get("limit"), 20);
                offset = intOr(pm.get("offset"), 0);
            }
            limit = Math.max(1, Math.min(limit, 200));
            offset = Math.max(0, offset);
            SessionStore store = bind.getSessionStore();
            if (store == null) {
                return fail(channel, ws, reqId, "session store is unavailable", "SERVICE_UNAVAILABLE");
            }
            try {
                SessionPage page = store.list(limit, offset);
                List<Map<String, Object>> sessions = page.sessions().stream().map(SessionMetadata::toMap).toList();
                return ok(channel, ws, reqId, Map.of("sessions", sessions, "total", page.total(),
                        "limit", page.limit(), "offset", page.offset()));
            } catch (RuntimeException error) {
                return fail(channel, ws, reqId, error.getMessage(), "INTERNAL_ERROR");
            }
        });

        channel.registerMethod("session.create", (ws, reqId, params, sessionId) -> {
            SessionStore store = bind.getSessionStore();
            if (store == null) {
                return fail(channel, ws, reqId, "session store is unavailable", "SERVICE_UNAVAILABLE");
            }
            try {
                String createToken = strOrEmpty(params.get("create_token")).strip();
                if (createToken.isEmpty()) {
                    createToken = UUID.randomUUID().toString();
                }
                ProjectBinding binding = resolveProjectBinding(bind.getProjectStore(), params);
                SessionCreateRequest request = new SessionCreateRequest(createToken, channel.getChannelId(),
                        strOrDefault(params.get("user_id"), WebChannel.LOCAL_USER_ID),
                        strOrEmpty(params.get("title")),
                        strOrDefault(params.get("mode"), "agent"), binding.workMode(),
                        strOrDefault(params.get("model_name"), strOrEmpty(params.get("model"))),
                        binding.projectId(), binding.projectDir());
                SessionCreateResult created = store.create(request);
                Map<String, Object> payload = new LinkedHashMap<>(created.metadata().toMap());
                payload.put("created", created.created());
                return ok(channel, ws, reqId, payload);
            } catch (ProjectStoreException error) {
                return fail(channel, ws, reqId, error.getMessage(), error.code());
            } catch (UnsupportedOperationException error) {
                return fail(channel, ws, reqId, error.getMessage(), "MODE_NOT_IMPLEMENTED");
            } catch (IllegalArgumentException error) {
                return fail(channel, ws, reqId, error.getMessage(), "BAD_REQUEST");
            }
        });

        channel.registerMethod("session.delete", (ws, reqId, params, sessionId) -> {
            if (!(params instanceof Map<?, ?>)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            String sid = strOrEmpty(((Map<?, ?>) params).get("session_id")).strip();
            if (sid.isEmpty()) {
                return fail(channel, ws, reqId, "session_id is required", "BAD_REQUEST");
            }
            SessionStore store = bind.getSessionStore();
            if (store == null) {
                return fail(channel, ws, reqId, "session store is unavailable", "SERVICE_UNAVAILABLE");
            }
            try {
                return store.delete(sid)
                        ? ok(channel, ws, reqId, Map.of("session_id", sid))
                        : fail(channel, ws, reqId, "session not found", "NOT_FOUND");
            } catch (IllegalArgumentException error) {
                return fail(channel, ws, reqId, error.getMessage(), "BAD_REQUEST");
            }
        });

        channel.registerMethod("session.get_metadata", (ws, reqId, params, sessionId) -> {
            if (!(params instanceof Map<?, ?> pm)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            String sid = strOrEmpty(pm.get("session_id")).strip();
            if (sid.isEmpty()) {
                return fail(channel, ws, reqId, "session_id is required", "BAD_REQUEST");
            }
            SessionStore store = bind.getSessionStore();
            if (store == null) {
                return fail(channel, ws, reqId, "session store is unavailable", "SERVICE_UNAVAILABLE");
            }
            try {
                return store.get(sid)
                        .map(metadata -> ok(channel, ws, reqId, metadata.toMap()))
                        .orElseGet(() -> fail(channel, ws, reqId, "session not found: " + sid, "NOT_FOUND"));
            } catch (IllegalArgumentException error) {
                return fail(channel, ws, reqId, error.getMessage(), "BAD_REQUEST");
            }
        });

        // session.switch validates persisted state before binding the current socket.
        channel.registerMethod("session.switch", (ws, reqId, params, sessionId) -> {
            String sid = params instanceof Map<?, ?> map ? strOrEmpty(map.get("session_id")).strip() : "";
            if (sid.isEmpty()) {
                return fail(channel, ws, reqId, "session_id is required", "BAD_REQUEST");
            }
            SessionStore store = bind.getSessionStore();
            if (store == null) {
                return fail(channel, ws, reqId, "session store is unavailable", "SERVICE_UNAVAILABLE");
            }
            try {
                return store.get(sid)
                        .map(metadata -> channel.bindSession(ws, sid)
                                ? ok(channel, ws, reqId, metadata.toMap()).thenCompose(ignored ->
                                        store.getContextUsage(sid)
                                                .map(usage -> channel.sendEvent(ws, "context.usage",
                                                        usage.toEventPayload(sid), null, null))
                                                .orElseGet(() -> CompletableFuture.completedFuture(null)))
                                : fail(channel, ws, reqId,
                                        "Session " + sid + " is already active in another window",
                                        "SESSION_IN_USE"))
                        .orElseGet(() -> fail(channel, ws, reqId, "session not found: " + sid, "NOT_FOUND"));
            } catch (IllegalArgumentException error) {
                return fail(channel, ws, reqId, error.getMessage(), "BAD_REQUEST");
            }
        });

        channel.registerMethod("session.rename", (ws, reqId, params, sessionId) -> {
            if (!(params instanceof Map<?, ?> pm)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            String sid = strOrEmpty(pm.get("session_id")).strip();
            if (sid.isEmpty()) {
                return fail(channel, ws, reqId, "session_id is required", "BAD_REQUEST");
            }
            SessionStore store = bind.getSessionStore();
            if (store == null) {
                return fail(channel, ws, reqId, "session store is unavailable", "SERVICE_UNAVAILABLE");
            }
            String title = params.containsKey("title") ? strOrEmpty(params.get("title")) : null;
            try {
                if (title == null) {
                    return store.get(sid)
                            .map(metadata -> ok(channel, ws, reqId,
                                    Map.of("session_id", sid, "title", metadata.title())))
                            .orElseGet(() -> fail(channel, ws, reqId, "session not found", "NOT_FOUND"));
                }
                return store.rename(sid, title)
                        .map(metadata -> ok(channel, ws, reqId,
                                Map.of("session_id", sid, "title", metadata.title())))
                        .orElseGet(() -> fail(channel, ws, reqId, "session not found", "NOT_FOUND"));
            } catch (IllegalArgumentException error) {
                return fail(channel, ws, reqId, error.getMessage(), "BAD_REQUEST");
            }
        });

        channel.registerMethod("session.pin", (ws, reqId, params, sessionId) -> {
            if (!(params instanceof Map<?, ?> pm)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            String sid = strOrEmpty(pm.get("session_id")).strip();
            if (sid.isEmpty()) {
                return fail(channel, ws, reqId, "session_id is required", "BAD_REQUEST");
            }
            if (!(pm.get("pinned") instanceof Boolean pinned)) {
                return fail(channel, ws, reqId, "pinned must be boolean", "BAD_REQUEST");
            }
            SessionStore store = bind.getSessionStore();
            if (store == null) {
                return fail(channel, ws, reqId, "session store is unavailable", "SERVICE_UNAVAILABLE");
            }
            try {
                return store.pin(sid, pinned)
                        .map(metadata -> ok(channel, ws, reqId,
                                Map.of("pinned", metadata.pinned(), "pin_order", metadata.pinOrder())))
                        .orElseGet(() -> fail(channel, ws, reqId, "session not found", "NOT_FOUND"));
            } catch (IllegalArgumentException error) {
                return fail(channel, ws, reqId, error.getMessage(), "BAD_REQUEST");
            }
        });
    }

    // path handlers
    private static void registerPathHandlers(WebChannel channel, WebHandlersBindParams bind) {
        channel.registerMethod("path.get", (ws, reqId, params, sessionId) -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("root_dir", Paths.getRootDir().toString());
            payload.put("workspace_dir", Paths.getWorkspaceDir().toString());
            payload.put("agent_root_dir", Paths.getAgentRootDir().toString());
            payload.put("agent_workspace_dir", Paths.getAgentWorkspaceDir().toString());
            payload.put("agent_memory_dir", Paths.getAgentMemoryDir().toString());
            payload.put("agent_sessions_dir", Paths.getAgentSessionsDir().toString());
            payload.put("interactions_dir", Paths.getInteractionsDir().toString());
            payload.put("env_file", Paths.getEnvFile().toString());
            payload.put("config_file", Paths.getConfigFile().toString());
            return ok(channel, ws, reqId, payload);
        });

        channel.registerMethod("path.set", (ws, reqId, params, sessionId) -> {
            LOG.warn("[path.set] not yet implemented");
            return fail(channel, ws, reqId, "path.set not yet implemented", "INTERNAL_ERROR");
        });

        channel.registerMethod("path.list_directories", (ws, reqId, params, sessionId) -> {
            Map<?, ?> values = params instanceof Map<?, ?> map ? map : Map.of();
            try {
                return ok(channel, ws, reqId, bind.getDirectoryService().listDirectories(
                        strOrEmpty(values.get("path")), boolOr(values.get("include_hidden"), false)));
            } catch (DirectoryAccessException error) {
                return fail(channel, ws, reqId, error.getMessage(), error.code());
            }
        });

        channel.registerMethod("path.create_directory", (ws, reqId, params, sessionId) -> {
            Map<?, ?> values = params instanceof Map<?, ?> map ? map : Map.of();
            try {
                return ok(channel, ws, reqId, bind.getDirectoryService().createDirectory(
                        strOrEmpty(values.get("parent_path")), strOrEmpty(values.get("name"))));
            } catch (DirectoryAccessException error) {
                return fail(channel, ws, reqId, error.getMessage(), error.code());
            }
        });

        // An explicit path confirms a server-browser selection. Without one,
        // Windows and macOS open the same native directory chooser as Python.
        channel.registerMethod("path.select_directory", (ws, reqId, params, sessionId) -> {
            Map<?, ?> values = params instanceof Map<?, ?> map ? map : Map.of();
            if (!values.containsKey("path")) {
                Object initialDirectory = values.get("initial_dir");
                if (initialDirectory != null && !(initialDirectory instanceof String)) {
                    return fail(channel, ws, reqId, "initial_dir must be string", "BAD_REQUEST");
                }
                return bind.getDirectoryService().selectDirectoryNative(strOrEmpty(initialDirectory))
                        .handle((payload, failure) -> {
                            if (failure == null) {
                                return ok(channel, ws, reqId, payload);
                            }
                            Throwable cause = failure instanceof CompletionException && failure.getCause() != null
                                    ? failure.getCause() : failure;
                            if (cause instanceof DirectoryAccessException directoryError) {
                                return fail(channel, ws, reqId, directoryError.getMessage(), directoryError.code());
                            }
                            LOG.warn("[path.select_directory] native picker failed: {}",
                                    cause.getClass().getSimpleName());
                            return fail(channel, ws, reqId, "native directory picker failed", "UNSUPPORTED");
                        }).thenCompose(response -> response);
            }
            try {
                return ok(channel, ws, reqId, bind.getDirectoryService().selectDirectory(
                        strOrEmpty(values.get("path"))));
            } catch (DirectoryAccessException error) {
                return fail(channel, ws, reqId, error.getMessage(), error.code());
            }
        });

        // path.select_file — native OS single-file picker
        channel.registerMethod("path.select_file", (ws, reqId, params, sessionId) -> {
            LOG.warn("[path.select_file] not yet implemented (native OS dialog)");
            return fail(channel, ws, reqId, "path.select_file not yet implemented", "UNSUPPORTED");
        });

        // path.select_files — native OS multi-file picker
        channel.registerMethod("path.select_files", (ws, reqId, params, sessionId) -> {
            LOG.warn("[path.select_files] not yet implemented (native OS dialog)");
            return fail(channel, ws, reqId, "path.select_files not yet implemented", "UNSUPPORTED");
        });
    }

    // Memory

    private static void registerMemoryHandlers(WebChannel channel, WebHandlersBindParams bind) {
        channel.registerMethod("memory.compute", (ws, reqId, params, sessionId) -> {
            LOG.warn("[memory.compute] not yet implemented (depends on agents.harness.memory_rpc)");
            return fail(channel, ws, reqId, "memory.compute not yet implemented", "INTERNAL_ERROR");
        });
    }

    // chat handlers
    private static void registerChatHandlers(WebChannel channel, WebHandlersBindParams bind) {
        channel.registerMethod("chat.send", (ws, reqId, params, sessionId) ->
                ok(channel, ws, reqId, Map.of("accepted", true, "session_id", sessionId)));

        channel.registerMethod("chat.resume", (ws, reqId, params, sessionId) ->
                ok(channel, ws, reqId, Map.of("accepted", true, "session_id", sessionId)));

        channel.registerMethod("chat.interrupt", (ws, reqId, params, sessionId) -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("accepted", true);
            payload.put("session_id", sessionId);
            if (params instanceof Map<?, ?> pm) {
                String intent = strOrNull(pm.get("intent"));
                if (intent != null && !intent.isEmpty()) {
                    payload.put("intent", intent);
                }
            }
            return ok(channel, ws, reqId, payload);
        });

        channel.registerMethod("chat.user_answer", (ws, reqId, params, sessionId) -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("accepted", true);
            payload.put("session_id", sessionId);
            if (params instanceof Map<?, ?> pm) {
                String requestId = strOrNull(pm.get("request_id"));
                if (requestId != null && !requestId.isEmpty()) {
                    payload.put("request_id", requestId);
                }
            }
            return ok(channel, ws, reqId, payload);
        });
    }

    // history handlers
    private static void registerHistoryHandlers(WebChannel channel, WebHandlersBindParams bind) {
        channel.registerMethod("history.get", (ws, reqId, params, sessionId) -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("accepted", true);
            payload.put("session_id", sessionId);
            if (params instanceof Map<?, ?> pm) {
                if (pm.containsKey("session_id")) {
                    payload.put("session_id", pm.get("session_id"));
                }
                if (pm.containsKey("page_idx")) {
                    payload.put("page_idx", pm.get("page_idx"));
                }
            }
            return ok(channel, ws, reqId, payload);
        });
    }

    // locale handlers
    private static void registerLocaleHandlers(WebChannel channel, WebHandlersBindParams bind) {
        channel.registerMethod("locale.get_conf", (ws, reqId, params, sessionId) -> {
            try {
                Map<String, Object> cfg = Config.getConfig();
                String lang = strOrEmpty(cfg.get("preferred_language"));
                if (lang.isEmpty()) {
                    lang = "zh";
                }
                lang = lang.strip().toLowerCase();
                if (!lang.equals("zh") && !lang.equals("en")) {
                    lang = "zh";
                }
                return ok(channel, ws, reqId, Map.of("preferred_language", lang));
            } catch (Exception e) {
                LOG.error("[locale.get_conf] {}", e.getMessage());
                return fail(channel, ws, reqId, e.getMessage(), "INTERNAL_ERROR");
            }
        });

        channel.registerMethod("locale.set_conf", (ws, reqId, params, sessionId) -> {
            if (!(params instanceof Map<?, ?>)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            Object langRaw = ((Map<?, ?>) params).get("preferred_language");
            if (!(langRaw instanceof String)) {
                return fail(channel, ws, reqId, "preferred_language must be string", "BAD_REQUEST");
            }
            String lang = ((String) langRaw).strip().toLowerCase();
            if (!lang.equals("zh") && !lang.equals("en")) {
                return fail(channel, ws, reqId, "preferred_language must be zh or en", "BAD_REQUEST");
            }
            try {
                Config.updatePreferredLanguageInConfig(lang);
                return ok(channel, ws, reqId, Map.of("preferred_language", lang));
            } catch (Exception e) {
                LOG.warn("[locale.set_conf] failed to write back config.yaml: {}", e.getMessage());
                return fail(channel, ws, reqId, e.getMessage(), "INTERNAL_ERROR");
            }
        });
    }

    // Updater

    private static void registerUpdaterHandlers(WebChannel channel, WebHandlersBindParams bind) {
        Object updaterService = bind.getUpdaterService();
        channel.registerMethod("updater.get_status", (ws, reqId, params, sessionId) -> {
            if (updaterService == null) {
                return fail(channel, ws, reqId, "updater not available", "SERVICE_UNAVAILABLE");
            }
            LOG.warn("[updater.get_status] not yet implemented");
            return fail(channel, ws, reqId, "updater.get_status not yet implemented", "INTERNAL_ERROR");
        });
        channel.registerMethod("updater.check", (ws, reqId, params, sessionId) -> {
            if (updaterService == null) {
                return fail(channel, ws, reqId, "updater not available", "SERVICE_UNAVAILABLE");
            }
            LOG.warn("[updater.check] not yet implemented");
            return fail(channel, ws, reqId, "updater.check not yet implemented", "INTERNAL_ERROR");
        });
        channel.registerMethod("updater.download", (ws, reqId, params, sessionId) -> {
            if (updaterService == null) {
                return fail(channel, ws, reqId, "updater not available", "SERVICE_UNAVAILABLE");
            }
            LOG.warn("[updater.download] not yet implemented");
            return fail(channel, ws, reqId, "updater.download not yet implemented", "INTERNAL_ERROR");
        });
        channel.registerMethod("updater.get_conf", (ws, reqId, params, sessionId) -> {
            if (updaterService == null) {
                return fail(channel, ws, reqId, "updater not available", "SERVICE_UNAVAILABLE");
            }
            LOG.warn("[updater.get_conf] not yet implemented");
            return fail(channel, ws, reqId, "updater.get_conf not yet implemented", "INTERNAL_ERROR");
        });
        channel.registerMethod("updater.set_conf", (ws, reqId, params, sessionId) -> {
            if (updaterService == null) {
                return fail(channel, ws, reqId, "updater not available", "SERVICE_UNAVAILABLE");
            }
            LOG.warn("[updater.set_conf] not yet implemented");
            return fail(channel, ws, reqId, "updater.set_conf not yet implemented", "INTERNAL_ERROR");
        });

        // updater.upgrade — start the upgrade process
        channel.registerMethod("updater.upgrade", (ws, reqId, params, sessionId) -> {
            if (updaterService == null) {
                return fail(channel, ws, reqId, "updater not available", "SERVICE_UNAVAILABLE");
            }
            LOG.warn("[updater.upgrade] not yet implemented (depends on UpdaterService.start_upgrade)");
            return fail(channel, ws, reqId, "updater.upgrade not yet implemented", "INTERNAL_ERROR");
        });

        // updater.reset_source — reset to default source config
        channel.registerMethod("updater.reset_source", (ws, reqId, params, sessionId) -> {
            if (updaterService == null) {
                return fail(channel, ws, reqId, "updater not available", "SERVICE_UNAVAILABLE");
            }
            LOG.warn("[updater.reset_source] not yet implemented (depends on UpdaterService)");
            return fail(channel, ws, reqId, "updater.reset_source not yet implemented", "INTERNAL_ERROR");
        });
    }

    // heartbeat handlers
    private static void registerHeartbeatHandlers(WebChannel channel, WebHandlersBindParams bind) {
        channel.registerMethod("heartbeat.get_conf", (ws, reqId, params, sessionId) -> {
            GatewayHeartbeatService hb = bind.getHeartbeatService();
            if (hb == null) {
                return fail(channel, ws, reqId, "heartbeat service not available", "SERVICE_UNAVAILABLE");
            }
            try {
                Map<String, Object> payload = new LinkedHashMap<>(hb.getHeartbeatConf());
                return ok(channel, ws, reqId, payload);
            } catch (Exception e) {
                LOG.error("[heartbeat.get_conf] {}", e.getMessage());
                return fail(channel, ws, reqId, e.getMessage(), "INTERNAL_ERROR");
            }
        });

        channel.registerMethod("heartbeat.set_conf", (ws, reqId, params, sessionId) -> {
            GatewayHeartbeatService hb = bind.getHeartbeatService();
            if (hb == null) {
                return fail(channel, ws, reqId, "heartbeat service not available", "SERVICE_UNAVAILABLE");
            }
            if (!(params instanceof Map<?, ?>)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            try {
                Map<?, ?> pm = (Map<?, ?>) params;
                Double every = pm.get("every") instanceof Number n ? n.doubleValue() : null;
                String target = strOrNull(pm.get("target"));
                @SuppressWarnings("unchecked")
                Map<String, String> activeHours = pm.get("active_hours") instanceof Map<?, ?> ah
                        ? toStringMap(ah) : null;
                hb.setHeartbeatConf(every, target, activeHours);
                Map<String, Object> payload = new LinkedHashMap<>(hb.getHeartbeatConf());
                return ok(channel, ws, reqId, payload);
            } catch (Exception e) {
                LOG.warn("[heartbeat.set_conf] {}", e.getMessage(), e);
                return fail(channel, ws, reqId, e.getMessage(), "INTERNAL_ERROR");
            }
        });

        channel.registerMethod("heartbeat.get_path", (ws, reqId, params, sessionId) -> {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("path", Paths.getDeepagentHeartbeatPath().toString());
            return ok(channel, ws, reqId, payload);
        });
    }

    // feishu channel handlers
    private static void registerFeishuChannelHandlers(WebChannel channel, WebHandlersBindParams bind) {
        channel.registerMethod("channel.feishu.get_conf", (ws, reqId, params, sessionId) -> {
            try {
                Map<String, Object> cfg = Config.getConfig();
                Map<String, Object> channels = asMap(cfg.get("channels"));
                Map<String, Object> feishu = asMap(channels.get("feishu"));
                return ok(channel, ws, reqId, feishu);
            } catch (Exception e) {
                LOG.error("[channel.feishu.get_conf] {}", e.getMessage());
                return fail(channel, ws, reqId, e.getMessage(), "INTERNAL_ERROR");
            }
        });

        channel.registerMethod("channel.feishu.set_conf", (ws, reqId, params, sessionId) -> {
            if (!(params instanceof Map<?, ?>)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> conf = new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) params);
                Config.updateChannelInConfig("feishu", conf);
                return ok(channel, ws, reqId, Map.of("ok", true));
            } catch (Exception e) {
                LOG.warn("[channel.feishu.set_conf] failed to write back config.yaml: {}", e.getMessage());
                return fail(channel, ws, reqId, e.getMessage(), "INTERNAL_ERROR");
            }
        });
    }

    // wechat channel handlers
    private static void registerWechatChannelHandlers(WebChannel channel, WebHandlersBindParams bind) {
        channel.registerMethod("channel.wechat.get_conf", (ws, reqId, params, sessionId) -> {
            try {
                Map<String, Object> cfg = Config.getConfig();
                Map<String, Object> channels = asMap(cfg.get("channels"));
                Map<String, Object> wechat = asMap(channels.get("wechat"));
                return ok(channel, ws, reqId, wechat);
            } catch (Exception e) {
                LOG.error("[channel.wechat.get_conf] {}", e.getMessage());
                return fail(channel, ws, reqId, e.getMessage(), "INTERNAL_ERROR");
            }
        });

        channel.registerMethod("channel.wechat.set_conf", (ws, reqId, params, sessionId) -> {
            if (!(params instanceof Map<?, ?>)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> conf = new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) params);
                Config.updateChannelInConfig("wechat", conf);
                return ok(channel, ws, reqId, Map.of("ok", true));
            } catch (Exception e) {
                LOG.warn("[channel.wechat.set_conf] failed to write back config.yaml: {}", e.getMessage());
                return fail(channel, ws, reqId, e.getMessage(), "INTERNAL_ERROR");
            }
        });

        channel.registerMethod("channel.wechat.get_login_ui", (ws, reqId, params, sessionId) -> {
            LOG.warn("[channel.wechat.get_login_ui] not yet implemented");
            return fail(channel, ws, reqId, "channel.wechat.get_login_ui not yet implemented", "INTERNAL_ERROR");
        });

        channel.registerMethod("channel.wechat.unbind", (ws, reqId, params, sessionId) -> {
            LOG.warn("[channel.wechat.unbind] not yet implemented");
            return fail(channel, ws, reqId, "channel.wechat.unbind not yet implemented", "INTERNAL_ERROR");
        });
    }

    // cron handlers
    private static void registerCronHandlers(WebChannel channel, WebHandlersBindParams bind) {
        channel.registerMethod("cron.job.list", (ws, reqId, params, sessionId) -> {
            CronController cc = bind.getCronController();
            if (cc == null) {
                return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
            }
            return cc.listJobs().thenCompose(jobs ->
                    ok(channel, ws, reqId, Map.of("jobs", jobs)));
        });

        channel.registerMethod("cron.job.get", (ws, reqId, params, sessionId) -> {
            CronController cc = bind.getCronController();
            if (cc == null) {
                return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
            }
            if (!(params instanceof Map<?, ?>)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            String jobId = strOrEmpty(((Map<?, ?>) params).get("id")).strip();
            if (jobId.isEmpty()) {
                return fail(channel, ws, reqId, "id is required", "BAD_REQUEST");
            }
            return cc.getJob(jobId).thenCompose(job -> {
                if (job == null) {
                    return fail(channel, ws, reqId, "job not found", "NOT_FOUND");
                }
                return ok(channel, ws, reqId, Map.of("job", job));
            });
        });

        channel.registerMethod("cron.job.create", (ws, reqId, params, sessionId) -> {
            CronController cc = bind.getCronController();
            if (cc == null) {
                return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
            }
            if (!(params instanceof Map<?, ?>)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> jobParams = new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) params);
            return cc.createJob(jobParams)
                    .thenCompose(job -> ok(channel, ws, reqId, Map.of("job", job)))
                    .exceptionally(e -> fail(channel, ws, reqId, e.getCause() != null ? e.getCause().getMessage() : e.getMessage(), "BAD_REQUEST").join());
        });

        channel.registerMethod("cron.job.update", (ws, reqId, params, sessionId) -> {
            CronController cc = bind.getCronController();
            if (cc == null) {
                return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
            }
            if (!(params instanceof Map<?, ?>)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            Map<?, ?> pm = (Map<?, ?>) params;
            String jobId = strOrEmpty(pm.get("id")).strip();
            if (jobId.isEmpty()) {
                return fail(channel, ws, reqId, "id is required", "BAD_REQUEST");
            }
            Object patchRaw = pm.get("patch");
            if (!(patchRaw instanceof Map<?, ?>)) {
                return fail(channel, ws, reqId, "patch must be object", "BAD_REQUEST");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> patch = new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) patchRaw);
            return cc.updateJob(jobId, patch)
                    .thenCompose(job -> ok(channel, ws, reqId, Map.of("job", job)))
                    .exceptionally(e -> {
                        Throwable cause = e.getCause() != null ? e.getCause() : e;
                        if (cause instanceof java.util.NoSuchElementException) {
                            return fail(channel, ws, reqId, "job not found", "NOT_FOUND").join();
                        }
                        return fail(channel, ws, reqId, cause.getMessage(), "BAD_REQUEST").join();
                    });
        });

        channel.registerMethod("cron.job.delete", (ws, reqId, params, sessionId) -> {
            CronController cc = bind.getCronController();
            if (cc == null) {
                return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
            }
            if (!(params instanceof Map<?, ?>)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            String jobId = strOrEmpty(((Map<?, ?>) params).get("id")).strip();
            if (jobId.isEmpty()) {
                return fail(channel, ws, reqId, "id is required", "BAD_REQUEST");
            }
            return cc.deleteJob(jobId).thenCompose(deleted -> {
                if (!deleted) {
                    return fail(channel, ws, reqId, "job not found", "NOT_FOUND");
                }
                return ok(channel, ws, reqId, Map.of("deleted", true));
            });
        });

        channel.registerMethod("cron.job.toggle", (ws, reqId, params, sessionId) -> {
            CronController cc = bind.getCronController();
            if (cc == null) {
                return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
            }
            if (!(params instanceof Map<?, ?>)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            Map<?, ?> pm = (Map<?, ?>) params;
            String jobId = strOrEmpty(pm.get("id")).strip();
            if (jobId.isEmpty()) {
                return fail(channel, ws, reqId, "id is required", "BAD_REQUEST");
            }
            if (!pm.containsKey("enabled")) {
                return fail(channel, ws, reqId, "enabled is required", "BAD_REQUEST");
            }
            boolean enabled = boolOr(pm.get("enabled"), false);
            return cc.toggleJob(jobId, enabled)
                    .thenCompose(job -> ok(channel, ws, reqId, Map.of("job", job)))
                    .exceptionally(e -> {
                        Throwable cause = e.getCause() != null ? e.getCause() : e;
                        if (cause instanceof java.util.NoSuchElementException) {
                            return fail(channel, ws, reqId, "job not found", "NOT_FOUND").join();
                        }
                        return fail(channel, ws, reqId, cause.getMessage(), "BAD_REQUEST").join();
                    });
        });

        channel.registerMethod("cron.job.preview", (ws, reqId, params, sessionId) -> {
            CronController cc = bind.getCronController();
            if (cc == null) {
                return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
            }
            if (!(params instanceof Map<?, ?>)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            Map<?, ?> pm = (Map<?, ?>) params;
            String jobId = strOrEmpty(pm.get("id")).strip();
            if (jobId.isEmpty()) {
                return fail(channel, ws, reqId, "id is required", "BAD_REQUEST");
            }
            int count = intOr(pm.get("count"), 5);
            return cc.previewJob(jobId, count)
                    .thenCompose(times -> ok(channel, ws, reqId, Map.of("times", times)))
                    .exceptionally(e -> fail(channel, ws, reqId,
                            e.getCause() != null ? e.getCause().getMessage() : e.getMessage(), "BAD_REQUEST").join());
        });

        channel.registerMethod("cron.job.run_now", (ws, reqId, params, sessionId) -> {
            CronController cc = bind.getCronController();
            if (cc == null) {
                return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
            }
            if (!(params instanceof Map<?, ?>)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            String jobId = strOrEmpty(((Map<?, ?>) params).get("id")).strip();
            if (jobId.isEmpty()) {
                return fail(channel, ws, reqId, "id is required", "BAD_REQUEST");
            }
            return cc.runNow(jobId)
                    .thenCompose(runId -> ok(channel, ws, reqId, Map.of("run_id", runId)))
                    .exceptionally(e -> fail(channel, ws, reqId,
                            e.getCause() != null ? e.getCause().getMessage() : e.getMessage(), "BAD_REQUEST").join());
        });

        // cron.job.meta — returns cron job schema metadata (modes, defaults, limits)
        channel.registerMethod("cron.job.meta", (ws, reqId, params, sessionId) -> {
            CronController cc = bind.getCronController();
            if (cc == null) {
                return fail(channel, ws, reqId, "cron not available", "INTERNAL_ERROR");
            }
            return ok(channel, ws, reqId,
                    com.openjiuwen.swarm.gateway.cron.CronJob.cronJobMetadata());
        });
    }

    // Permissions

    private static void registerPermissionsHandlers(WebChannel channel, WebHandlersBindParams bind) {
        channel.registerMethod("permissions.owner_scopes.get", (ws, reqId, params, sessionId) -> {
            try {
                Map<String, Object> payload = Config.getPermissionsOwnerScopes();
                return ok(channel, ws, reqId, payload);
            } catch (Exception e) {
                LOG.error("[permissions.owner_scopes.get] {}", e.getMessage());
                return fail(channel, ws, reqId, e.getMessage(), "INTERNAL_ERROR");
            }
        });

        channel.registerMethod("permissions.owner_scopes.set", (ws, reqId, params, sessionId) -> {
            if (!(params instanceof Map<?, ?>)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            try {
                Map<?, ?> pm = (Map<?, ?>) params;
                @SuppressWarnings("unchecked")
                Map<String, Object> ownerScopes = pm.get("owner_scopes") instanceof Map<?, ?> os
                        ? new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) os) : new LinkedHashMap<>();
                String denyGuidance = strOrNull(pm.get("deny_guidance_message"));
                Config.updatePermissionsOwnerScopesInConfig(ownerScopes, denyGuidance);
                return ok(channel, ws, reqId, Map.of("ok", true));
            } catch (Exception e) {
                LOG.error("[permissions.owner_scopes.set] {}", e.getMessage());
                return fail(channel, ws, reqId, e.getMessage(), "INTERNAL_ERROR");
            }
        });

        // Permission methods that require the agent-side policy service.
        String[] permMethods = {
            "permissions.tools.get", "permissions.tools.set", "permissions.tools.update", "permissions.tools.delete",
            "permissions.rules.get", "permissions.rules.create", "permissions.rules.update", "permissions.rules.delete",
            "permissions.approval_overrides.get", "permissions.approval_overrides.delete"
        };
        for (String method : permMethods) {
            channel.registerMethod(method, (ws, reqId, params, sessionId) -> {
                LOG.warn("[{}] not yet implemented (depends on permissions_config_rpc)", method);
                return fail(channel, ws, reqId, method + " not yet implemented", "INTERNAL_ERROR");
            });
        }
    }

    // memory forbidden handlers
    private static void registerMemoryForbiddenHandlers(WebChannel channel, WebHandlersBindParams bind) {
        channel.registerMethod("memory.forbidden.get", (ws, reqId, params, sessionId) -> {
            try {
                Map<String, Object> cfg = Config.getConfig();
                Map<String, Object> memory = asMap(cfg.get("memory"));
                Map<String, Object> forbidden = asMap(memory.get("forbidden_memory_definition"));
                return ok(channel, ws, reqId, forbidden);
            } catch (Exception e) {
                LOG.error("[memory.forbidden.get] {}", e.getMessage());
                return fail(channel, ws, reqId, e.getMessage(), "INTERNAL_ERROR");
            }
        });

        channel.registerMethod("memory.forbidden.set", (ws, reqId, params, sessionId) -> {
            if (!(params instanceof Map<?, ?>)) {
                return fail(channel, ws, reqId, "params must be object", "BAD_REQUEST");
            }
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> updates = new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) params);
                Config.updateMemoryForbiddenInConfig(updates);
                return ok(channel, ws, reqId, Map.of("ok", true));
            } catch (Exception e) {
                LOG.error("[memory.forbidden.set] {}", e.getMessage());
                return fail(channel, ws, reqId, e.getMessage(), "INTERNAL_ERROR");
            }
        });
    }

    // Harness

    private static void registerHarnessHandlers(WebChannel channel, WebHandlersBindParams bind) {
        String[] harnessForwardMethods = {
            "harness.packages", "harness.packages.scan", "harness.activate", "harness.delete"
        };
        for (String method : harnessForwardMethods) {
            channel.registerMethod(method, (ws, reqId, params, sessionId) -> {
                LOG.warn("[{}] not yet implemented (depends on AutoHarnessService)", method);
                return fail(channel, ws, reqId, method + " not yet implemented", "INTERNAL_ERROR");
            });
        }

        channel.registerMethod("harness.import", (ws, reqId, params, sessionId) -> {
            LOG.warn("[harness.import] not yet implemented (depends on AutoHarnessService)");
            return fail(channel, ws, reqId, "harness.import not yet implemented", "INTERNAL_ERROR");
        });

        channel.registerMethod("harness.export", (ws, reqId, params, sessionId) -> {
            LOG.warn("[harness.export] not yet implemented (depends on AutoHarnessService)");
            return fail(channel, ws, reqId, "harness.export not yet implemented", "INTERNAL_ERROR");
        });
    }

    // on_connect
    private static void registerOnConnect(WebChannel channel, WebHandlersBindParams bind) {
        channel.onConnect((ws, readyFuture) -> {
            AgentServerClient ac = bind.getAgentClient();
            boolean serverReady = ac instanceof WebSocketAgentServerClient wsc && wsc.isServerReady();
            if (ac == null || !serverReady) {
                LOG.debug("[on_connect] Agent not ready, skipping connection.ack");
                return CompletableFuture.completedFuture(null);
            }
            String sid = makeSessionId();
            Message ackMsg = new Message();
            ackMsg.setId("ack-" + sid);
            ackMsg.setType("event");
            ackMsg.setChannelId(channel.getChannelId());
            ackMsg.setSessionId(sid);
            ackMsg.setParams(new LinkedHashMap<>());
            ackMsg.setTimestamp(System.currentTimeMillis() / 1000.0);
            ackMsg.setOk(true);
            ackMsg.setEventType(EventType.CONNECTION_ACK);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("session_id", sid);
            payload.put("mode", "BUILD");
            payload.put("tools", List.of());
            payload.put("protocol_version", "1.0");
            ackMsg.setPayload(payload);

            Object mh = resolve(bind.getMessageHandler());
            if (mh != null) {
                LOG.debug("[on_connect] publishing ack via message_handler (stub)");
                return channel.send(ackMsg);
            }
            return channel.send(ackMsg);
        });
    }

    // Projects

    private static void registerProjectHandlers(WebChannel channel, WebHandlersBindParams bind) {
        channel.registerMethod("project.list", (ws, reqId, params, sessionId) -> {
            ProjectStore projects = bind.getProjectStore();
            SessionStore sessions = bind.getSessionStore();
            if (projects == null || sessions == null) {
                return ok(channel, ws, reqId, Map.of("projects", List.of(), "total", 0));
            }
            try {
                String filter = strOrDefault(params.get("filter"), "all");
                if (!Set.of("all", "pinned", "unpinned").contains(filter)) {
                    filter = "all";
                }
                String workMode = strOrEmpty(params.get("work_mode")).toLowerCase();
                boolean includeHidden = Boolean.TRUE.equals(params.get("include_hidden"));
                List<ProjectMetadata> all = projects.list(true);
                Set<String> visible = visibleProjectIds(all);
                List<SessionMetadata> sessionList = sessions.listAll();
                List<Map<String, Object>> result = new ArrayList<>();
                for (ProjectMetadata project : all) {
                    if ((!includeHidden && project.hidden()) || (!workMode.isEmpty()
                            && !workMode.equals(project.workMode()))) {
                        continue;
                    }
                    if (("pinned".equals(filter) && !project.pinned())
                            || ("unpinned".equals(filter) && project.pinned())) {
                        continue;
                    }
                    result.add(projectInfo(project, null, projectStats(project.projectId(), visible, sessionList)));
                }
                result.sort(projectInfoComparator());
                if (!"pinned".equals(filter)) {
                    if (workMode.isEmpty() || WorkMode.DEFAULT_WEB_WORK_MODE.equals(workMode)) {
                        result.add(projectInfo(null, WorkMode.DEFAULT_PROJECT_ID_WORK,
                                projectStats(WorkMode.DEFAULT_PROJECT_ID_WORK, visible, sessionList)));
                    }
                    if (workMode.isEmpty() || WorkMode.DEFAULT_TUI_WORK_MODE.equals(workMode)) {
                        result.add(projectInfo(null, WorkMode.DEFAULT_PROJECT_ID_CODE,
                                projectStats(WorkMode.DEFAULT_PROJECT_ID_CODE, visible, sessionList)));
                    }
                    if ("design".equals(workMode)) {
                        Map<String, Object> designProject = projectInfo(null,
                                WorkMode.DEFAULT_PROJECT_ID_WORK,
                                projectStats(WorkMode.DEFAULT_PROJECT_ID_WORK, visible, sessionList));
                        designProject.put("work_mode", "design");
                        result.add(designProject);
                    }
                }
                return ok(channel, ws, reqId, Map.of("projects", result, "total", result.size()));
            } catch (ProjectStoreException error) {
                return fail(channel, ws, reqId, error.getMessage(), error.code());
            } catch (SwarmException error) {
                return fail(channel, ws, reqId, error.getMessage(), "INTERNAL_ERROR");
            }
        });
        channel.registerMethod("project.info", (ws, reqId, params, sessionId) -> {
            String projectId = strOrEmpty(params.get("project_id"));
            if (projectId.isEmpty()) {
                return fail(channel, ws, reqId, "project_id is required", "BAD_REQUEST");
            }
            ProjectStore projects = bind.getProjectStore();
            SessionStore sessions = bind.getSessionStore();
            if (projects == null || sessions == null) {
                return fail(channel, ws, reqId, "project store is unavailable", "SERVICE_UNAVAILABLE");
            }
            try {
                List<ProjectMetadata> all = projects.list(true);
                Set<String> visible = visibleProjectIds(all);
                ProjectMetadata project = WorkMode.isDefaultProjectId(projectId) ? null
                        : projects.get(projectId).filter(value -> !value.hidden()
                                || Boolean.TRUE.equals(params.get("include_hidden"))).orElse(null);
                if (!WorkMode.isDefaultProjectId(projectId) && project == null) {
                    return fail(channel, ws, reqId, "project not found", "NOT_FOUND");
                }
                Map<String, Object> info = projectInfo(project,
                        WorkMode.isDefaultProjectId(projectId) ? projectId : null,
                        projectStats(projectId, visible, sessions.listAll()));
                Map<String, Object> payload = new LinkedHashMap<>(info);
                payload.put("project", info);
                return ok(channel, ws, reqId, payload);
            } catch (ProjectStoreException error) {
                return fail(channel, ws, reqId, error.getMessage(), error.code());
            }
        });
        channel.registerMethod("project.get_sessions", (ws, reqId, params, sessionId) -> {
            return sendProjectSessions(channel, ws, reqId, params, bind, false);
        });
        channel.registerMethod("project.get_cron_sessions", (ws, reqId, params, sessionId) -> {
            return sendProjectSessions(channel, ws, reqId, params, bind, true);
        });
        channel.registerMethod("project.create", (ws, reqId, params, sessionId) -> {
            ProjectStore store = bind.getProjectStore();
            if (store == null) {
                return fail(channel, ws, reqId, "project store is unavailable", "SERVICE_UNAVAILABLE");
            }
            try {
                ProjectCreateResult created = store.createOrRestore(strOrEmpty(params.get("name")),
                        strOrEmpty(params.get("project_dir")),
                        strOrDefault(params.get("work_mode"), WorkMode.DEFAULT_WEB_WORK_MODE));
                Map<String, Object> info = projectInfo(created.project(), null, ProjectStats.empty());
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("project_id", created.project().projectId());
                payload.put("project_dir", created.project().projectDir());
                payload.put("restored", created.restored());
                payload.put("work_mode", created.project().workMode());
                payload.put("git", info.get("git"));
                payload.put("project", info);
                return ok(channel, ws, reqId, payload);
            } catch (ProjectStoreException error) {
                return fail(channel, ws, reqId, error.getMessage(), error.code());
            } catch (SwarmException error) {
                return fail(channel, ws, reqId, error.getMessage(), "INTERNAL_ERROR");
            }
        });
        channel.registerMethod("project.rename", (ws, reqId, params, sessionId) -> {
            return mutateProject(channel, ws, reqId, bind.getProjectStore(), params, "rename");
        });
        channel.registerMethod("project.pin", (ws, reqId, params, sessionId) -> {
            return mutateProject(channel, ws, reqId, bind.getProjectStore(), params, "pin");
        });
        channel.registerMethod("project.remove", (ws, reqId, params, sessionId) -> {
            return mutateProject(channel, ws, reqId, bind.getProjectStore(), params, "remove",
                    bind.getSessionStore());
        });
        channel.registerMethod("project.restore", (ws, reqId, params, sessionId) -> {
            return mutateProject(channel, ws, reqId, bind.getProjectStore(), params, "restore",
                    bind.getSessionStore());
        });
        channel.registerMethod("project.pinned_sessions", (ws, reqId, params, sessionId) -> {
            SessionStore store = bind.getSessionStore();
            if (store == null) {
                return fail(channel, ws, reqId, "session store is unavailable", "SERVICE_UNAVAILABLE");
            }
            List<Map<String, Object>> sessions = store.listAll().stream().filter(SessionMetadata::pinned)
                    .sorted(Comparator.comparingInt(SessionMetadata::pinOrder))
                    .map(SessionMetadata::toMap).toList();
            return ok(channel, ws, reqId, Map.of("sessions", sessions));
        });
    }

    private static CompletableFuture<Void> sendProjectSessions(WebChannel channel, Session ws, String requestId,
            Map<String, Object> params, WebHandlersBindParams bind, boolean cronOnly) {
        String projectId = strOrEmpty(params.get("project_id"));
        if (projectId.isEmpty()) {
            return fail(channel, ws, requestId, "project_id is required", "BAD_REQUEST");
        }
        ProjectStore projects = bind.getProjectStore();
        SessionStore sessions = bind.getSessionStore();
        if (projects == null || sessions == null) {
            return fail(channel, ws, requestId, "project/session store is unavailable", "SERVICE_UNAVAILABLE");
        }
        try {
            List<ProjectMetadata> all = projects.list(true);
            Set<String> visible = visibleProjectIds(all);
            if (!WorkMode.isDefaultProjectId(projectId)
                    && all.stream().noneMatch(project -> project.projectId().equals(projectId) && !project.hidden())) {
                return fail(channel, ws, requestId, "project not found", "NOT_FOUND");
            }
            String cronId = strOrEmpty(params.get("cron_id"));
            List<SessionMetadata> matches = sessions.listAll().stream()
                    .filter(metadata -> "web".equals(metadata.channelId()))
                    .filter(metadata -> metadata.pinned() == false)
                    .filter(metadata -> cronOnly == !metadata.cronId().isEmpty())
                    .filter(metadata -> !cronOnly || cronId.isEmpty() || cronId.equals(metadata.cronId()))
                    .filter(metadata -> projectId.equals(attributedProject(metadata, visible)))
                    .sorted(Comparator.comparingDouble(SessionMetadata::lastUserMessageAt).reversed()
                            .thenComparing(SessionMetadata::sessionId))
                    .toList();
            int offset = Math.max(0, intOr(params.get("offset"), 0));
            int requestedLimit = intOr(params.get("limit"), matches.size());
            int limit = requestedLimit <= 0 ? matches.size() : requestedLimit;
            int from = Math.min(offset, matches.size());
            int to = Math.min(from + limit, matches.size());
            List<Map<String, Object>> payload = matches.subList(from, to).stream()
                    .map(SessionMetadata::toMap).toList();
            return ok(channel, ws, requestId, Map.of("sessions", payload, "total", matches.size()));
        } catch (ProjectStoreException error) {
            return fail(channel, ws, requestId, error.getMessage(), error.code());
        }
    }

    private static CompletableFuture<Void> mutateProject(WebChannel channel, Session ws, String requestId,
            ProjectStore store, Map<String, Object> params, String operation) {
        return mutateProject(channel, ws, requestId, store, params, operation, null);
    }

    private static CompletableFuture<Void> mutateProject(WebChannel channel, Session ws, String requestId,
            ProjectStore store, Map<String, Object> params, String operation, SessionStore sessions) {
        if (store == null) {
            return fail(channel, ws, requestId, "project store is unavailable", "SERVICE_UNAVAILABLE");
        }
        String projectId = strOrEmpty(params.get("project_id"));
        if (projectId.isEmpty()) {
            return fail(channel, ws, requestId, "project_id is required", "BAD_REQUEST");
        }
        try {
            int affectedSessions = 0;
            Optional<ProjectMetadata> result;
            if ("rename".equals(operation)) {
                result = store.rename(projectId, strOrEmpty(params.get("name")));
            } else if ("pin".equals(operation)) {
                if (!(params.get("pinned") instanceof Boolean pinned)) {
                    return fail(channel, ws, requestId, "pinned must be boolean", "BAD_REQUEST");
                }
                result = store.pin(projectId, pinned);
            } else if ("remove".equals(operation)) {
                Optional<ProjectMetadata> current = store.get(projectId);
                if (current.isEmpty()) {
                    return fail(channel, ws, requestId, "project not found", "NOT_FOUND");
                }
                if (current.get().hidden()) {
                    return ok(channel, ws, requestId, Map.of(
                            "project_id", projectId, "hidden", true, "affected_sessions", 0));
                }
                affectedSessions = countProjectSessions(projectId, store, sessions);
                result = store.hide(projectId);
            } else if ("restore".equals(operation)) {
                affectedSessions = countProjectSessions(projectId, store, sessions);
                result = store.restore(projectId);
            } else {
                return fail(channel, ws, requestId, "unsupported project operation", "BAD_REQUEST");
            }
            if (result.isEmpty()) {
                return fail(channel, ws, requestId, "project not found", "NOT_FOUND");
            }
            ProjectMetadata project = result.get();
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("project_id", project.projectId());
            payload.put("name", project.name());
            payload.put("pinned", project.pinned());
            payload.put("pin_order", project.pinOrder());
            payload.put("hidden", project.hidden());
            payload.put("restored", !project.hidden());
            payload.put("work_mode", project.workMode());
            if ("remove".equals(operation) || "restore".equals(operation)) {
                payload.put("affected_sessions", affectedSessions);
            }
            return ok(channel, ws, requestId, payload);
        } catch (ProjectStoreException error) {
            return fail(channel, ws, requestId, error.getMessage(), error.code());
        }
    }

    private static int countProjectSessions(String projectId, ProjectStore projects, SessionStore sessions) {
        if (sessions == null) {
            return 0;
        }
        Set<String> visible = visibleProjectIds(projects.list(true));
        if (projects.get(projectId).map(ProjectMetadata::hidden).orElse(true)) {
            visible = new java.util.HashSet<>(visible);
            visible.add(projectId);
        }
        Set<String> attribution = visible;
        return (int) sessions.listAll().stream().filter(metadata -> !metadata.pinned())
                .filter(metadata -> metadata.cronId().isEmpty())
                .filter(metadata -> projectId.equals(attributedProject(metadata, attribution))).count();
    }

    private static ProjectBinding resolveProjectBinding(ProjectStore store, Map<String, Object> params) {
        String projectId = strOrEmpty(params.get("project_id"));
        String projectDir = strOrEmpty(params.get("project_dir"));
        String requestedMode = strOrDefault(params.get("work_mode"), WorkMode.DEFAULT_WEB_WORK_MODE)
                .toLowerCase();
        if (!WorkMode.SUPPORTED_WORK_MODES.contains(requestedMode)) {
            throw new ProjectStoreException("BAD_REQUEST", "invalid work_mode");
        }
        if (WorkMode.isDefaultProjectId(projectId)) {
            if (!projectDir.isEmpty()) {
                throw new ProjectStoreException("BAD_REQUEST", "project_dir requires a matching project_id");
            }
            String defaultId = projectId.isEmpty() ? WorkMode.resolveDefaultProjectId(requestedMode) : projectId;
            String defaultMode = WorkMode.DEFAULT_PROJECT_ID_CODE.equals(defaultId)
                    ? WorkMode.DEFAULT_TUI_WORK_MODE : WorkMode.DEFAULT_WEB_WORK_MODE;
            return new ProjectBinding(defaultId, "", defaultMode);
        }
        if (store == null) {
            throw new ProjectStoreException("SERVICE_UNAVAILABLE", "project store is unavailable");
        }
        ProjectMetadata project = store.get(projectId).filter(value -> !value.hidden())
                .orElseThrow(() -> new ProjectStoreException("NOT_FOUND", "project not found"));
        if (params.containsKey("work_mode") && !requestedMode.equals(project.workMode())) {
            throw new ProjectStoreException("BAD_REQUEST", "work_mode does not match project");
        }
        if (!projectDir.isEmpty()) {
            if (!Path.of(projectDir).isAbsolute()) {
                throw new ProjectStoreException("BAD_REQUEST", "project_dir must be an absolute path");
            }
            try {
                if (!Path.of(projectDir).toRealPath().equals(Path.of(project.projectDir()).toRealPath())) {
                    throw new ProjectStoreException("BAD_REQUEST", "project_dir does not match project");
                }
            } catch (java.io.IOException error) {
                throw new ProjectStoreException("BAD_REQUEST", "project_dir cannot be resolved");
            }
        }
        return new ProjectBinding(project.projectId(), project.projectDir(), project.workMode());
    }

    private static Set<String> visibleProjectIds(List<ProjectMetadata> projects) {
        return projects.stream().filter(project -> !project.hidden()).map(ProjectMetadata::projectId)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private static String attributedProject(SessionMetadata metadata, Set<String> visibleProjectIds) {
        if (visibleProjectIds.contains(metadata.projectId())) {
            return metadata.projectId();
        }
        return WorkMode.resolveDefaultProjectId(metadata.workMode());
    }

    private static ProjectStats projectStats(String projectId, Set<String> visible,
            List<SessionMetadata> sessions) {
        int count = 0;
        Double lastMessageAt = null;
        Double lastUserMessageAt = null;
        for (SessionMetadata metadata : sessions) {
            if (!"web".equals(metadata.channelId()) || metadata.pinned() || !metadata.cronId().isEmpty()
                    || !projectId.equals(attributedProject(metadata, visible))) {
                continue;
            }
            count++;
            lastMessageAt = lastMessageAt == null ? metadata.lastMessageAt()
                    : Math.max(lastMessageAt, metadata.lastMessageAt());
            lastUserMessageAt = lastUserMessageAt == null ? metadata.lastUserMessageAt()
                    : Math.max(lastUserMessageAt, metadata.lastUserMessageAt());
        }
        return new ProjectStats(count, lastMessageAt, lastUserMessageAt);
    }

    private static Map<String, Object> projectInfo(ProjectMetadata project, String defaultId, ProjectStats stats) {
        boolean isDefault = project == null;
        String workMode = isDefault && WorkMode.DEFAULT_PROJECT_ID_CODE.equals(defaultId)
                ? WorkMode.DEFAULT_TUI_WORK_MODE
                : isDefault ? WorkMode.DEFAULT_WEB_WORK_MODE : project.workMode();
        Map<String, Object> git = new LinkedHashMap<>();
        git.put("enabled", false);
        git.put("repo_root", "");
        git.put("initialized_by_jiuwenswarm", false);
        git.put("detected_at", 0);
        git.put("status", "disabled");
        git.put("branch", "");
        git.put("error", "");
        git.put("error_code", "");
        git.put("hint", "");
        git.put("is_dirty", false);
        if (!isDefault) {
            git.putAll(project.git());
        }
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("project_id", isDefault ? defaultId : project.projectId());
        info.put("name", isDefault ? "默认项目" : project.name());
        info.put("project_dir", isDefault ? "" : project.projectDir());
        info.put("pinned", !isDefault && project.pinned());
        info.put("pin_order", isDefault ? 0 : project.pinOrder());
        info.put("is_default", isDefault);
        info.put("hidden", !isDefault && project.hidden());
        info.put("work_mode", workMode);
        info.put("git", git);
        info.put("session_count", stats.sessionCount());
        info.put("last_message_at", stats.lastMessageAt());
        info.put("last_user_message_at", stats.lastUserMessageAt());
        info.put("created_at", isDefault ? 0.0D : project.createdAt());
        info.put("updated_at", isDefault ? 0.0D : project.updatedAt());
        return info;
    }

    private static Comparator<Map<String, Object>> projectInfoComparator() {
        return Comparator.<Map<String, Object>, Boolean>comparing(value -> !Boolean.TRUE.equals(value.get("pinned")))
                .thenComparingInt(value -> intOr(value.get("pin_order"), Integer.MAX_VALUE))
                .thenComparing((left, right) -> Double.compare(
                        numberOr(right.get("last_user_message_at"), -1.0D),
                        numberOr(left.get("last_user_message_at"), -1.0D)))
                .thenComparing(value -> String.valueOf(value.get("project_id")));
    }

    private record ProjectBinding(String projectId, String projectDir, String workMode) {
    }

    private record ProjectStats(int sessionCount, Double lastMessageAt, Double lastUserMessageAt) {
        private static ProjectStats empty() {
            return new ProjectStats(0, null, null);
        }
    }

    // Project Git operations

    private static void registerProjectGitHandlers(WebChannel channel, WebHandlersBindParams bind) {
        channel.registerMethod("project.git.status", (ws, reqId, params, sessionId) -> {
            return inspectProjectGit(channel, ws, reqId, params, bind, false);
        });
        channel.registerMethod("project.git.probe", (ws, reqId, params, sessionId) -> {
            return inspectProjectGit(channel, ws, reqId, params, bind, true);
        });
        channel.registerMethod("project.git.init", (ws, reqId, params, sessionId) -> {
            return gitMutation(channel, ws, reqId, params, bind, project -> {
                ProjectGitStatus status = PROJECT_GIT.initialize(project,
                        strOrDefault(params.get("initial_branch"), "main"));
                persistGit(bind, project.projectId(), status);
                return status.toPayload(project);
            });
        });
        channel.registerMethod("project.git.switch_branch", (ws, reqId, params, sessionId) -> {
            return gitMutation(channel, ws, reqId, params, bind, project -> {
                Map<String, Object> result = PROJECT_GIT.switchBranch(project,
                        strOrEmpty(params.get("branch")), strictBoolean(params, "require_clean", false));
                persistGitPayload(bind, project.projectId(), result.get("status"));
                return result;
            });
        });
        channel.registerMethod("project.git.create_branch", (ws, reqId, params, sessionId) -> {
            return gitMutation(channel, ws, reqId, params, bind, project -> {
                Map<String, Object> result = PROJECT_GIT.createBranch(project,
                        strOrEmpty(params.get("branch")), optionalString(params, "start_point"),
                        strictBoolean(params, "checkout", true));
                persistGitPayload(bind, project.projectId(), result.get("status"));
                return result;
            });
        });
        channel.registerMethod("project.git.commit", (ws, reqId, params, sessionId) -> {
            return gitMutation(channel, ws, reqId, params, bind, project -> {
                if (!(params.get("message") instanceof String message) || message.isBlank()) {
                    throw new ProjectGitException("BAD_REQUEST", "message must be a non-empty string");
                }
                boolean amend = strictBoolean(params, "amend", false);
                List<String> paths = params.containsKey("paths")
                        ? strictStringList(params.get("paths"), "paths") : List.of();
                boolean stageAll = strictBoolean(params, "stage_all", !params.containsKey("paths") && !amend);
                boolean noVerify = strictBoolean(params, "no_verify", false);
                Map<String, Object> result = PROJECT_GIT.commit(project, message,
                        stageAll, paths, amend, noVerify);
                persistGitPayload(bind, project.projectId(), result.get("status"));
                return result;
            });
        });
        channel.registerMethod("project.git.push", (ws, reqId, params, sessionId) -> {
            return gitMutation(channel, ws, reqId, params, bind, project -> {
                String remote = optionalString(params, "remote");
                String branch = optionalString(params, "branch");
                Map<String, Object> result = PROJECT_GIT.push(project, remote == null ? "origin" : remote,
                        branch, strictBoolean(params, "set_upstream", false),
                        strictBoolean(params, "force", false), strictBoolean(params, "delete", false));
                persistGitPayload(bind, project.projectId(), result.get("status"));
                return result;
            });
        });
        channel.registerMethod("project.git.diff_status", (ws, reqId, params, sessionId) -> {
            return gitMutation(channel, ws, reqId, params, bind, project -> {
                String selectedSession = requireProjectSession(bind, project, params);
                return bind.getProjectDiffService().projectStatus(project, selectedSession,
                        boolOr(params.get("include_files"), false), boolOr(params.get("include_hunks"), false));
            });
        });
        channel.registerMethod("project.git.turn_diff_list", (ws, reqId, params, sessionId) -> {
            return gitMutation(channel, ws, reqId, params, bind, project -> {
                String selectedSession = requireProjectSession(bind, project, params);
                int cursor = Math.max(0, intOr(params.get("cursor"), 0));
                int requestedLimit = intOr(params.get("limit"), 50);
                List<Map<String, Object>> all = bind.getProjectDiffService()
                        .listTurns(selectedSession, 0, 0, true, false);
                List<Map<String, Object>> page = bind.getProjectDiffService().listTurns(selectedSession, requestedLimit,
                        cursor, true, false);
                int limit = requestedLimit <= 0 ? all.size() : Math.min(requestedLimit, 200);
                int next = Math.min(all.size(), cursor + page.size());
                ProjectGitStatus status = new ProjectGitInspector().inspect(project);
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("project_id", project.projectId());
                payload.put("session_id", selectedSession);
                payload.put("repo_root", status.repoRoot().isBlank() ? null : status.repoRoot());
                payload.put("branch", status.branch().isBlank() ? null : status.branch());
                payload.put("base_head", status.head().isBlank() ? null : status.head());
                payload.put("turns", page);
                payload.put("cursor", cursor);
                payload.put("next_cursor", next);
                payload.put("has_more", next < all.size());
                payload.put("limit", limit);
                payload.put("total", all.size());
                return payload;
            });
        });
        channel.registerMethod("project.git.turn_diff", (ws, reqId, params, sessionId) -> {
            return gitMutation(channel, ws, reqId, params, bind, project -> {
                String selectedSession = requireProjectSession(bind, project, params);
                Integer turnIndex = params.get("turn_index") == null ? null : intOr(params.get("turn_index"), -1);
                Map<String, Object> turn = bind.getProjectDiffService().turn(selectedSession,
                        strOrNull(params.get("change_set_id")), turnIndex,
                        boolOr(params.get("include_files"), true), boolOr(params.get("include_hunks"), true));
                if (turn.isEmpty()) {
                    throw new ProjectGitException("TURN_DIFF_NOT_FOUND", "turn diff was not found");
                }
                return turn;
            });
        });
    }

    private static CompletableFuture<Void> gitMutation(WebChannel channel, Session ws, String requestId,
            Map<String, Object> params, WebHandlersBindParams bind,
            java.util.function.Function<ProjectMetadata, Map<String, Object>> operation) {
        try {
            ProjectMetadata project = requireGitProject(bind, strOrEmpty(params.get("project_id")));
            return ok(channel, ws, requestId, operation.apply(project));
        } catch (ProjectGitException error) {
            return fail(channel, ws, requestId, error.getMessage(), error.code());
        } catch (IllegalArgumentException error) {
            return fail(channel, ws, requestId, error.getMessage(), "BAD_REQUEST");
        }
    }

    private static ProjectMetadata requireGitProject(WebHandlersBindParams bind, String projectId) {
        ProjectStore store = bind.getProjectStore();
        if (store == null) {
            throw new ProjectGitException("SERVICE_UNAVAILABLE", "project store is unavailable");
        }
        if (projectId == null || projectId.isBlank() || WorkMode.isDefaultProjectId(projectId)) {
            throw new ProjectGitException("PROJECT_NOT_FOUND", "project not found");
        }
        ProjectMetadata project = store.get(projectId).filter(value -> !value.hidden()).orElseThrow(
                () -> new ProjectGitException("PROJECT_NOT_FOUND", "project not found"));
        if (!"code".equals(project.workMode())) {
            throw new ProjectGitException("WORK_MODE_MISMATCH", "Git operations require a code project");
        }
        return project;
    }

    private static String requireProjectSession(WebHandlersBindParams bind, ProjectMetadata project,
            Map<String, Object> params) {
        String sessionId = strOrEmpty(params.get("session_id")).strip();
        if (sessionId.isEmpty() || bind.getSessionStore() == null) {
            throw new ProjectGitException("SESSION_NOT_FOUND", "session was not found");
        }
        SessionMetadata session = bind.getSessionStore().get(sessionId).orElseThrow(
                () -> new ProjectGitException("SESSION_NOT_FOUND", "session was not found"));
        if (!project.projectId().equals(session.projectId()) || !"code".equals(session.workMode())) {
            throw new ProjectGitException("SESSION_PROJECT_MISMATCH", "session is not bound to this code project");
        }
        return sessionId;
    }

    private static void persistGit(WebHandlersBindParams bind, String projectId, ProjectGitStatus status) {
        if (bind.getProjectStore() != null) {
            bind.getProjectStore().updateGit(projectId, status.toSnapshot());
        }
    }

    private static void persistGitPayload(WebHandlersBindParams bind, String projectId, Object rawStatus) {
        if (!(rawStatus instanceof Map<?, ?> status) || bind.getProjectStore() == null) {
            return;
        }
        Object rawRepo = status.get("repo");
        Object rawTree = status.get("working_tree");
        if (!(rawRepo instanceof Map<?, ?> repo) || !(rawTree instanceof Map<?, ?> tree)) {
            return;
        }
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("enabled", boolOr(repo.get("is_git"), false));
        snapshot.put("repo_root", strOrEmpty(repo.get("repo_root")));
        snapshot.put("branch", strOrEmpty(repo.get("branch")));
        snapshot.put("status", boolOr(repo.get("is_git"), false) ? "ready" : "not_initialized");
        snapshot.put("is_dirty", boolOr(tree.get("is_dirty"), false));
        snapshot.put("detected_at", numberOr(status.get("generated_at"), 0.0D));
        bind.getProjectStore().updateGit(projectId, snapshot);
    }

    private static CompletableFuture<Void> inspectProjectGit(WebChannel channel, Session ws, String requestId,
            Map<String, Object> params, WebHandlersBindParams bind, boolean persistSnapshot) {
        ProjectStore store = bind.getProjectStore();
        if (store == null) {
            return fail(channel, ws, requestId, "project store is unavailable", "SERVICE_UNAVAILABLE");
        }
        String projectId = strOrEmpty(params.get("project_id")).strip();
        if (projectId.isEmpty() || WorkMode.isDefaultProjectId(projectId)) {
            return fail(channel, ws, requestId, "project not found", "PROJECT_NOT_FOUND");
        }
        ProjectMetadata project;
        try {
            project = store.get(projectId).filter(value -> !value.hidden())
                    .orElseThrow(() -> new ProjectGitException("PROJECT_NOT_FOUND", "project not found"));
            ProjectGitStatus status = new ProjectGitInspector().inspect(project);
            if (persistSnapshot) {
                project = store.updateGit(projectId, status.toSnapshot()).orElseThrow(
                        () -> new ProjectGitException("PROJECT_NOT_FOUND", "project not found"));
            }
            return ok(channel, ws, requestId, status.toPayload(project));
        } catch (ProjectGitException error) {
            return fail(channel, ws, requestId, error.getMessage(), error.code());
        } catch (IllegalArgumentException error) {
            return fail(channel, ws, requestId, error.getMessage(), "BAD_REQUEST");
        }
    }

    // OpenAI account authentication

    private static void registerOpenaiAccountHandlers(WebChannel channel, WebHandlersBindParams bind) {
        channel.registerMethod("openai_account.auth.status", (ws, reqId, params, sessionId) -> {
            LOG.warn("[openai_account.auth.status] not yet implemented (depends on openai_account helpers)");
            return fail(channel, ws, reqId, "openai_account.auth.status not yet implemented", "INTERNAL_ERROR");
        });
        channel.registerMethod("openai_account.auth.start_login", (ws, reqId, params, sessionId) -> {
            LOG.warn("[openai_account.auth.start_login] not yet implemented (depends on openai_account helpers)");
            return fail(channel, ws, reqId, "openai_account.auth.start_login not yet implemented", "INTERNAL_ERROR");
        });
        channel.registerMethod("openai_account.auth.pending_login", (ws, reqId, params, sessionId) -> {
            LOG.warn("[openai_account.auth.pending_login] not yet implemented (depends on openai_account helpers)");
            return fail(channel, ws, reqId, "openai_account.auth.pending_login not yet implemented", "INTERNAL_ERROR");
        });
        channel.registerMethod("openai_account.auth.poll_login", (ws, reqId, params, sessionId) -> {
            LOG.warn("[openai_account.auth.poll_login] not yet implemented (depends on openai_account helpers)");
            return fail(channel, ws, reqId, "openai_account.auth.poll_login not yet implemented", "INTERNAL_ERROR");
        });
        channel.registerMethod("openai_account.auth.logout", (ws, reqId, params, sessionId) -> {
            LOG.warn("[openai_account.auth.logout] not yet implemented (depends on openai_account helpers)");
            return fail(channel, ws, reqId, "openai_account.auth.logout not yet implemented", "INTERNAL_ERROR");
        });
        channel.registerMethod("openai_account.models.list", (ws, reqId, params, sessionId) -> {
            LOG.warn("[openai_account.models.list] not yet implemented (depends on openai_account helpers)");
            return fail(channel, ws, reqId, "openai_account.models.list not yet implemented", "INTERNAL_ERROR");
        });
    }

    // External CLI integration

    private static void registerExternalCliHandlers(WebChannel channel, WebHandlersBindParams bind) {
        channel.registerMethod("external_cli.detect", (ws, reqId, params, sessionId) -> {
            LOG.warn("[external_cli.detect] not yet implemented (depends on local CLI detection)");
            return fail(channel, ws, reqId, "external_cli.detect not yet implemented", "INTERNAL_ERROR");
        });
        channel.registerMethod("external_cli.install_status", (ws, reqId, params, sessionId) -> {
            LOG.warn("[external_cli.install_status] not yet implemented (depends on local CLI detection)");
            return fail(channel, ws, reqId, "external_cli.install_status not yet implemented", "INTERNAL_ERROR");
        });
    }

    // media / document handlers
    private static void registerMediaDocumentHandlers(WebChannel channel, WebHandlersBindParams bind) {
        channel.registerMethod("media.persist", (ws, reqId, params, sessionId) ->
                ok(channel, ws, reqId, com.openjiuwen.swarm.gateway.MediaAttachments.persistChatMedia(
                        params, resolveMediaSession(sessionId, params))));
        channel.registerMethod("file.upload_chunk", (ws, reqId, params, sessionId) -> {
            try {
                return ok(channel, ws, reqId, DesignerUploads.upload(
                        params instanceof Map<?, ?> map ? map : Map.of()));
            } catch (IllegalArgumentException error) {
                return fail(channel, ws, reqId, error.getMessage(), "BAD_REQUEST");
            } catch (IllegalStateException error) {
                return fail(channel, ws, reqId, "upload failed", "INTERNAL_ERROR");
            }
        });
        channel.registerMethod("media.discard", (ws, reqId, params, sessionId) ->
                ok(channel, ws, reqId, Map.of("deleted", com.openjiuwen.swarm.gateway.MediaAttachments
                        .discardChatMedia(params, resolveMediaSession(sessionId, params)))));
        channel.registerMethod("document.persist", (ws, reqId, params, sessionId) -> {
            LOG.warn("[document.persist] not yet implemented (depends on document_attachments)");
            return fail(channel, ws, reqId, "document.persist not yet implemented", "INTERNAL_ERROR");
        });
        channel.registerMethod("document.formats", (ws, reqId, params, sessionId) -> {
            // Returns forbidden formats list; backed by DocumentAttachments
            try {
                java.util.List<String> forbidden = com.openjiuwen.swarm.gateway.DocumentAttachments
                        .forbiddenFormats();
                return ok(channel, ws, reqId, Map.of("forbidden_formats", forbidden));
            } catch (Exception e) {
                LOG.warn("[document.formats] error: {}", e.getMessage());
                return ok(channel, ws, reqId, Map.of("forbidden_formats", List.of()));
            }
        });
    }

    /**
     * Prefer the channel-bound session id and fall back to the explicit request field, matching
     * how uploads name the per-session directory.
     */
    private static String resolveMediaSession(String sessionId, Map<String, Object> params) {
        if (sessionId != null && !sessionId.isBlank()) {
            return sessionId;
        }
        Object requested = params.get("session_id");
        return requested == null ? null : String.valueOf(requested);
    }

    // hooks handlers
    private static void registerHooksHandlers(WebChannel channel, WebHandlersBindParams bind) {
        channel.registerMethod("hooks.list", (ws, reqId, params, sessionId) -> {
            LOG.warn("[hooks.list] not yet implemented (depends on hooks config)");
            return fail(channel, ws, reqId, "hooks.list not yet implemented", "INTERNAL_ERROR");
        });
    }

    // util
    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> m) {
            return new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) m);
        }
        return new LinkedHashMap<>();
    }

    private static void setIfAbsent(Map<String, Object> map, String key, String value) {
        map.putIfAbsent(key, value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> toStringMap(Map<?, ?> m) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            out.put(String.valueOf(e.getKey()), e.getValue() == null ? "" : String.valueOf(e.getValue()));
        }
        return out;
    }
}
