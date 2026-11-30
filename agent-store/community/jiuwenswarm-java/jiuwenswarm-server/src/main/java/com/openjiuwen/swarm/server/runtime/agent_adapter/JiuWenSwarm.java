/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import com.openjiuwen.swarm.common.schema.agent.AgentRequest;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;
import com.openjiuwen.swarm.server.runtime.skill.SkillManager;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.stream.Stream;

/**
 * JiuWenSwarm unified facade.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/agent_adapter/interface.py:JiuWenSwarm}
 * (~3000 lines). Agent execution is delegated to a typed
 * {@link AgentAdapter}; capabilities outside the installed runtime
 * return explicit failures rather than successful placeholder data.</p>
 *
 * <p>Deep and Code execution use concrete adapters. Capabilities owned by
 * later phases, such as Skill package mutation and recap generation, fail
 * with typed errors until their runtime contracts are available.</p>
 *
 * @since 0.2.5
 */
public class JiuWenSwarm {

    private static final Logger LOG = LoggerFactory.getLogger(JiuWenSwarm.class);

    /**
     * Bounded hand-off buffer between the agent producer and the
     * WebSocket consumer. An unbounded queue lets a fast Team
     * runtime retain every pending {@code AgentResponseChunk}
     * while a slow client is sending earlier chunks, which raises
     * the process RSS across short-lived TUI sessions. Mirrors
     * Python's {@code STREAM_QUEUE_MAXSIZE = 64}.
     */
    public static final int STREAM_QUEUE_MAXSIZE = 64;

    // ── State (mirrors Python __init__) ──

    protected AgentAdapter adapter;
    protected String sdkName;
    protected String adapterMode;
    protected SkillManager skillManager;
    protected Object sessionManager;     // SessionManager (partial)
    protected SkillDevService skilldevService;
    /** Keyed by session id. Holds live session-scoped state. */
    protected final ConcurrentMap<String, Object> liveSessionRuntimes = new ConcurrentHashMap<>();

    /**
     * Default lazy constructor. Mirrors Python's
     * {@code JiuWenSwarm.__init__}. The full init body calls
     * {@code _prepareSkillLibrary()} + {@code _getSkilldevService()}
     * lazily; the agent adapter is built on first request via
     * {@code _ensureAdapter()}.
     */
    public JiuWenSwarm() {
        init();
    }

    /**
     * Mirrors Python's {@code __init__}. Calls
     * {@code _prepareSkillLibrary()} (legacy per-workspace view
     * retirement) and constructs the lazy SkillDev service handle.
     */
    protected void init() {
        try {
            prepareSkillLibrary();
        } catch (Exception ex) {
            LOG.warn("[JiuWenSwarm] skill library preparation failed: {}", ex.getMessage());
        }
        // Process-level composition injects the catalog and SkillDev service;
        // individual agent facades do not create competing lifecycle owners.
    }

    // ── Private helpers (Python _prepare_skill_library, _get_skilldev_service, etc.) ──

    /**
     * Pin the single Skill library and retire legacy per-workspace
     * views. Mirrors Python's
     * {@code _prepare_skill_library}.
     *
     * <p>The body calls three SDK helpers
     * ({@code configure_agent_teams_home},
     * {@code configure_skill_library},
     * {@code migrate_team_skill_views}) that live in the
     * agent-teams bootstrap module and have no Java port yet.
     * Until then this is a no-op with a debug log.</p>
     */
    protected void prepareSkillLibrary() {
        LOG.debug("[JiuWenSwarm] prepareSkillLibrary: no-op pending agent-teams port");
    }

    /**
     * Lazy accessor for the SkillDev service. Mirrors Python's
     * {@code _get_skilldev_service}.
     */
    protected SkillDevService getSkilldevService() {
        if (skilldevService == null) {
            synchronized (this) {
                if (skilldevService == null) {
                    LOG.info("[JiuWenSwarm] SkillDevService is unavailable until workspace injection is configured");
                }
            }
        }
        return skilldevService;
    }

    /**
     * Ensure the underlying {@link AgentAdapter} is built.
     * Mirrors Python's {@code _ensure_adapter}. The body resolves
     * the SDK choice (openJiuWen core vs fallback) and constructs
     * the adapter lazily on first request.
     */
    protected AgentAdapter ensureAdapter(String mode) {
        String resolvedMode = AgentAdapterFactory.MODE_CODE.equals(mode)
                ? AgentAdapterFactory.MODE_CODE : AgentAdapterFactory.MODE_AGENT;
        if (adapter == null || !resolvedMode.equals(adapterMode)) {
            synchronized (this) {
                if (adapter == null || !resolvedMode.equals(adapterMode)) {
                    AgentAdapter previous = adapter;
                    sdkName = resolveSdkChoice();
                    adapter = AgentAdapterFactory.createAdapter(sdkName, resolvedMode);
                    adapterMode = resolvedMode;
                    if (previous != null) {
                        previous.close();
                    }
                    LOG.info("[JiuWenSwarm] Initialized adapter: sdk={}, mode={}", sdkName, resolvedMode);
                }
            }
        }
        return adapter;
    }

    /**
     * Resolve the SDK choice from environment / config. Mirrors
     * Python's {@code resolve_sdk_choice}.
     */
    protected String resolveSdkChoice() {
        return AgentAdapterFactory.resolveSdkChoice();
    }

    /**
     * Pick the adapter mode for an incoming request. Mirrors
     * Python's {@code _adapter_mode_for_request}. The Python
     * reads {@code work_mode} from the request to decide between
     * Deep / Code; this Java port returns the default {@code mode}
     * parameter when no explicit work_mode is present.
     */
    protected String adapterModeForRequest(AgentRequest request, String defaultMode) {
        if (request == null) {
            return defaultMode;
        }
        Map<String, Object> params = request.getParams();
        if (params != null) {
            Object workMode = params.get("work_mode");
            if (workMode != null) {
                String wm = String.valueOf(workMode);
                if (!wm.isEmpty()) {
                    return wm;
                }
            }
        }
        return defaultMode;
    }

    /**
     * Hook invoked when a SkillNet install completes. Mirrors
     * Python's {@code _on_skillnet_install_complete}.
     */
    protected void onSkillnetInstallComplete() {
        LOG.debug("[JiuWenSwarm] onSkillnetInstallComplete: no-op");
    }

    // ── Public API: AgentAdapter contract ──

    /**
     * Initialise the underlying SDK agent. Mirrors Python's
     * {@code create_instance}.
     */
    public CompletableFuture<Void> createInstance(
            Map<String, Object> config, String mode, String subMode) {
        AgentAdapter selected = ensureAdapter(mode);
        return selected.createInstance(config, mode, subMode).thenRun(() ->
                LOG.info("[JiuWenSwarm] createInstance: config_keys={} mode={} sub_mode={}",
                        config == null ? 0 : config.size(), mode, subMode));
    }

    /**
     * Reload the agent config from disk. Mirrors Python's
     * {@code reload_agent_config}. The Python signature is
     * {@code reload_agent_config(config_base, env_overrides,
     * target_session_id)}; the Java port mirrors that with a
     * single Map carrying all three under canonical keys.
     */
    public CompletableFuture<Void> reloadAgentConfig(Map<String, Object> config) {
        String mode = config == null ? "agent" : String.valueOf(config.getOrDefault("mode", "agent"));
        AgentAdapter selected = ensureAdapter(mode);
        Map<String, Object> envOverrides = map(config == null ? null : config.get("env_overrides"));
        String targetSessionId = config == null ? null : text(config.get("target_session_id"));
        return selected.reloadAgentConfig(config, envOverrides, targetSessionId);
    }

    /**
     * Prepare the session: build the inputs map for the
     * incoming request, including mode routing + system prompt
     * merging. Mirrors Python's {@code prepare_session}.
     */
    public CompletableFuture<Map<String, Object>> prepareSession(
            AgentRequest request, String mode) {
        String resolvedMode = adapterModeForRequest(request, mode);
        ensureAdapter(resolvedMode);
        return CompletableFuture.completedFuture(buildInputs(request, resolvedMode));
    }

    /**
     * Build the inputs map for an {@link AgentRequest}. Mirrors
     * Python's {@code build_inputs}. The returned Map carries
     * {@code query}, {@code session_id}, {@code channel_id},
     * {@code request_id}, and {@code mode}.
     */
    public Map<String, Object> buildInputs(AgentRequest request) {
        return buildInputs(request, "agent");
    }

    public Map<String, Object> buildInputs(AgentRequest request, String mode) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (request == null) {
            return result;
        }
        result.put("query", extractQuery(request));
        result.put("session_id", request.getSessionId());
        result.put("channel_id", request.getChannelId());
        result.put("request_id", request.getRequestId());
        result.put("mode", mode);
        result.put(UserTurn.TEAM_USER_TURN_KEY, UserTurn.fromRequest(request));
        return result;
    }

    /**
     * Extract the user query from a request. The Java
     * {@link AgentRequest} doesn't expose a top-level
     * {@code query()} accessor; the convention is to read the
     * {@code "query"} key from {@code request.getParams()}.
     */
    private String extractQuery(AgentRequest request) {
        Map<String, Object> params = request.getParams();
        if (params == null) {
            return "";
        }
        Object q = params.get("query");
        return q == null ? "" : String.valueOf(q);
    }

    /**
     * Build an error {@link AgentResponse} for the given request.
     */
    private AgentResponse errorResponse(AgentRequest request, String message) {
        AgentResponse resp = new AgentResponse(
                request == null ? null : request.getRequestId(),
                request == null ? null : request.getChannelId());
        resp.setOk(false);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("error", message);
        resp.setPayload(payload);
        return resp;
    }

    /**
     * Build a complete terminal {@link AgentResponseChunk}.
     */
    private AgentResponseChunk completeChunk(AgentRequest request) {
        AgentResponseChunk chunk = new AgentResponseChunk(
                request == null ? null : request.getRequestId(),
                request == null ? null : request.getChannelId());
        chunk.setComplete(true);
        return chunk;
    }

    /**
     * Build an error {@link AgentResponseChunk}.
     */
    private AgentResponseChunk errorChunk(AgentRequest request, String message) {
        AgentResponseChunk chunk = new AgentResponseChunk(
                request == null ? null : request.getRequestId(),
                request == null ? null : request.getChannelId());
        chunk.setComplete(true);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("error", message);
        chunk.setPayload(payload);
        return chunk;
    }

    /**
     * Process a single non-streaming request. Mirrors Python's
     * {@code process_message}.
     */
    public CompletableFuture<AgentResponse> processMessage(AgentRequest request) {
        try {
            String mode = adapterModeForRequest(request, AgentAdapterFactory.MODE_AGENT);
            AgentAdapter a = ensureAdapter(mode);
            Map<String, Object> inputs = prepareSession(request, mode).join();
            return a.processMessageImpl(request, inputs)
                    .exceptionally(ex -> {
                        LOG.error("[JiuWenSwarm] processMessage failed: {}", ex.getMessage());
                        String msg = ex.getMessage() == null
                                ? ex.getClass().getSimpleName() : ex.getMessage();
                        return errorResponse(request, msg);
                    });
        } catch (Exception ex) {
            LOG.error("[JiuWenSwarm] processMessage setup failed: {}", ex.getMessage());
            String msg = ex.getMessage() == null
                    ? ex.getClass().getSimpleName() : ex.getMessage();
            return CompletableFuture.completedFuture(errorResponse(request, msg));
        }
    }

    /**
     * Process a streaming request, yielding chunks. Mirrors
     * Python's {@code process_message_stream}.
     */
    @SuppressWarnings("unchecked")
    public Stream<AgentResponseChunk> processMessageStream(AgentRequest request) {
        List<AgentResponseChunk> chunks = new ArrayList<>();
        try {
            String mode = adapterModeForRequest(request, AgentAdapterFactory.MODE_AGENT);
            AgentAdapter a = ensureAdapter(mode);
            Map<String, Object> inputs = prepareSession(request, mode).join();
            Object rawStream = a.processMessageStreamImpl(request, inputs);
            if (rawStream == null) {
                chunks.add(completeChunk(request));
                return chunks.stream();
            }
            if (rawStream instanceof Stream<?> s) {
                return (Stream<AgentResponseChunk>) s;
            }
            if (rawStream instanceof Iterable<?> it) {
                for (Object o : it) {
                    if (o instanceof AgentResponseChunk c) {
                        chunks.add(c);
                    }
                }
            }
            return chunks.stream();
        } catch (Exception ex) {
            LOG.error("[JiuWenSwarm] processMessageStream failed: {}", ex.getMessage());
            String msg = ex.getMessage() == null
                    ? ex.getClass().getSimpleName() : ex.getMessage();
            chunks.add(errorChunk(request, msg));
            return chunks.stream();
        }
    }

    /**
     * Get the live single harness instance (no creation). Mirrors
     * Python's {@code get_instance}.
     */
    public Object getInstance() {
        AgentAdapter current = adapter;
        return current == null ? null : current.getInstance();
    }

    /**
     * Ensure a single harness instance exists (idempotent). Mirrors
     * Python's {@code ensure_instance}.
     */
    public CompletableFuture<Object> ensureInstance() {
        return ensureAdapter(AgentAdapterFactory.MODE_AGENT).ensureInstance();
    }

    /**
     * Get the live session-scoped instance by session id. Mirrors
     * Python's {@code get_live_session_instance}.
     */
    public Object getLiveSessionInstance(String sessionId) {
        if (sessionId == null) {
            return null;
        }
        return liveSessionRuntimes.get(sessionId);
    }

    /**
     * Ensure a session-scoped instance exists, creating if needed.
     * Mirrors Python's {@code ensure_live_session_instance}.
     */
    public CompletableFuture<Object> ensureLiveSessionInstance(String sessionId) {
        return CompletableFuture.supplyAsync(() -> {
            if (sessionId == null) {
                return null;
            }
            return liveSessionRuntimes.computeIfAbsent(sessionId, k -> {
                AgentAdapter selected = ensureAdapter(AgentAdapterFactory.MODE_AGENT);
                LOG.info("[JiuWenSwarm] ensureLiveSessionInstance: bound adapter for {}", k);
                return selected.ensureInstance().join();
            });
        });
    }

    /**
     * Apply a (de)activated package change to all session adapters.
     * Mirrors Python's
     * {@code apply_package_change_to_session_adapters}.
     */
    public CompletableFuture<Void> applyPackageChangeToSessionAdapters(
            String operation, String configPath) {
        return CompletableFuture.failedFuture(new AgentAdapterException("CAPABILITY_NOT_AVAILABLE",
                "Runtime package changes require the Phase 5 SkillManager revision pipeline"));
    }

    /**
     * Compress a session's context window. Mirrors Python's
     * {@code compress_context}.
     */
    public CompletableFuture<Map<String, Object>> compressContext(
            String sessionId, Map<String, Object> options) {
        return ensureAdapter("agent").compact(sessionId, options == null ? Map.of() : options);
    }

    /**
     * Read the current context usage for a session. Mirrors
     * Python's {@code get_context_usage}.
     */
    public CompletableFuture<Map<String, Object>> getContextUsage(String sessionId) {
        return CompletableFuture.failedFuture(new AgentAdapterException("CAPABILITY_NOT_AVAILABLE",
                "Agent Runtime Java does not expose context usage yet"));
    }

    /**
     * Generate a recap for a session. Mirrors Python's
     * {@code generate_recap}.
     */
    public CompletableFuture<Map<String, Object>> generateRecap(
            String sessionId, Map<String, Object> options) {
        return CompletableFuture.failedFuture(new AgentAdapterException("CAPABILITY_NOT_AVAILABLE",
                "Agent Runtime Java does not expose recap generation yet"));
    }

    /**
     * Compact a partial session. Mirrors Python's
     * {@code compact_partial}.
     */
    public CompletableFuture<Map<String, Object>> compactPartial(
            String sessionId, Map<String, Object> options) {
        Map<String, Object> resolved = new LinkedHashMap<>(options == null ? Map.of() : options);
        resolved.put("partial", true);
        return ensureAdapter("agent").compact(sessionId, resolved);
    }

    /**
     * Generate a "by the way" answer for a session. Mirrors
     * Python's {@code generate_btw_answer}.
     */
    public CompletableFuture<Map<String, Object>> generateBtwAnswer(
            String sessionId, String question) {
        return CompletableFuture.failedFuture(new AgentAdapterException("CAPABILITY_NOT_AVAILABLE",
                "Agent Runtime Java does not expose side-question generation yet"));
    }

    /**
     * Tear down the runtime for a session. Mirrors Python's
     * {@code cleanup_session_runtime}. Returns {@code true} when
     * the runtime was actually removed.
     */
    public CompletableFuture<Boolean> cleanupSessionRuntime(String sessionId) {
        if (sessionId == null) {
            return CompletableFuture.completedFuture(Boolean.FALSE);
        }
        Object removed = liveSessionRuntimes.remove(sessionId);
        if (removed == null || adapter == null) {
            return CompletableFuture.completedFuture(removed != null);
        }
        return adapter.reset(sessionId).handle((ignored, error) -> {
            if (error != null) {
                LOG.warn("[JiuWenSwarm] session reset during cleanup failed: {}", error.getMessage());
            }
            return Boolean.TRUE;
        });
    }

    /**
     * Whether this agent currently holds a session runtime for
     * {@code sessionId}. Mirrors Python's
     * {@code has_session_runtime}.
     */
    public boolean hasSessionRuntime(String sessionId) {
        return sessionId != null && liveSessionRuntimes.containsKey(sessionId);
    }

    /**
     * Cancel any in-flight work owned by this agent. Mirrors
     * Python's {@code cancel_inflight_work}.
     */
    public CompletableFuture<Void> cancelInflightWork(String logPrefix) {
        AgentAdapter selected;
        synchronized (this) {
            selected = adapter;
            adapter = null;
            adapterMode = null;
            liveSessionRuntimes.clear();
        }
        if (selected != null) {
            selected.close();
        }
        LOG.info("{} cancelInflightWork: closed the active adapter", logPrefix == null ? "" : logPrefix);
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Release all resources held by the agent. Mirrors Python's
     * {@code cleanup}.
     */
    public CompletableFuture<Void> cleanup() {
        return CompletableFuture.runAsync(() -> {
            liveSessionRuntimes.clear();
            AgentAdapter selected = adapter;
            if (selected != null) {
                selected.close();
            }
            adapter = null;
            adapterMode = null;
            sdkName = null;
            LOG.info("[JiuWenSwarm] cleanup complete");
        });
    }

    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> source)) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, item) -> result.put(String.valueOf(key), item));
        return result;
    }

    private static String text(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    // ── State accessors used by AgentManager / AgentWarmPool ──

    public AgentAdapter getAdapter() {
        return adapter;
    }

    public String getSdkName() {
        return sdkName;
    }

    public void setSdkName(String sdkName) {
        this.sdkName = sdkName;
    }

    public SkillManager getSkillManager() {
        return skillManager;
    }

    public Object getSessionManager() {
        return sessionManager;
    }

    public void setSessionManager(Object sessionManager) {
        this.sessionManager = sessionManager;
    }

    public void setSkillManager(SkillManager skillManager) {
        this.skillManager = skillManager;
    }

    public void setSkilldevService(SkillDevService skilldevService) {
        this.skilldevService = skilldevService;
    }

    /**
     * Whether this agent has a live harness instance.
     */
    public boolean hasInstance() {
        return adapter != null;
    }

    /**
     * Set the adapter (used by AgentWarmPool when reusing a
     * cached instance).
     */
    public void setAdapter(AgentAdapter adapter) {
        this.adapter = adapter;
        this.adapterMode = adapter instanceof JiuwenSwarmCodeAdapter
                ? AgentAdapterFactory.MODE_CODE
                : adapter == null ? null : AgentAdapterFactory.MODE_AGENT;
    }
}
