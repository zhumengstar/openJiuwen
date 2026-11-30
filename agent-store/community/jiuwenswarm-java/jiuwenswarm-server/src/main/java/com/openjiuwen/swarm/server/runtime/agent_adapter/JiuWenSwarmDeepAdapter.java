/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import com.openjiuwen.swarm.common.schema.agent.AgentRequest;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;
import com.openjiuwen.swarm.agents.harness.common.prompt.UserPromptBuilder;
import com.openjiuwen.swarm.server.runtime.agent.HistoryAwareCoreAgentHandler;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.app.lifecycle.ActiveStreamRegistry;
import com.openjiuwen.service.app.orchestrator.DefaultServeOrchestrator;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;
import com.openjiuwen.swarm.common.SensitiveDataFilter;
import com.openjiuwen.swarm.server.e2a.QueryChunkEventMapper;
import com.openjiuwen.swarm.server.runtime.agent.PooledAgentHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * Deep SDK adapter (Harness/DeepAgent) — Python's
 * {@code jiuwenswarm/server/runtime/agent_adapter/interface_deep.py}.
 *
 * <p>The adapter owns Swarm prompt/rail policy and translates the legacy
 * AgentRequest schema. Model execution, task leases, streaming cancellation,
 * and conversation reset are delegated to Agent Runtime Java's public
 * {@link ServeOrchestrator} API.</p>
 *
 * <h2>Field set</h2>
 * The Java fields below mirror the Python {@code __init__} (lines
 * 1201-1347 of the source). The {@code _RUNTIME_STATE_WRITE_LIMIT}
 * class-level semaphore and the per-adapter goal-bookkeeping
 * fields are also reproduced so a later translation can extend the
 * class without re-reading the original file.
 *
 * @since 0.2.5
 */
public class JiuWenSwarmDeepAdapter implements AgentAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(JiuWenSwarmDeepAdapter.class);
    private static final int STREAM_BUFFER_CAPACITY = 64;
    private static final AtomicInteger STREAM_THREAD_SEQUENCE = new AtomicInteger();

    // ── Class-level constants (mirror Python class attributes) ───────────────
    public static final long SESSION_ADAPTER_IDLE_TTL_SEC = 2L * 60L * 60L;
    public static final int SESSION_ADAPTER_EVICT_BATCH_SIZE = 3;
    public static final double SESSION_ADAPTER_RELOAD_RETRY_INTERVAL_SEC = 30.0;

    /**
     * Card id used for the root DeepAgent. Mirrors Python's
     * {@code _AGENT_CARD_ID} module constant (interface_deep.py).
     */
    public static final String AGENT_CARD_ID = "jiuwenswarm.deep.main";

    // ── Instance state (1-to-1 mirror of Python __init__) ──────────────────

    // DeepAgent handle
    protected Object instance;
    protected String projectDir;
    protected String workspaceDir;
    protected String agentName = "main_agent";
    protected boolean isCodeAgent = false;
    protected boolean visionToolsRegistered = false;
    protected boolean audioToolsRegistered = false;
    protected boolean videoToolRegistered = false;
    protected boolean imageGenToolRegistered = false;

    // Model
    protected Object model;
    protected Object modelClientConfig;
    protected Object modelRequestConfig;
    protected Object lastResolvedModel;
    protected Map<String, Object> configBaseCache;
    protected Map<String, Object> configCache = new ConcurrentHashMap<>();

    // Rails
    protected Object filesystemRail;
    protected Object skillRail;
    protected Object streamEventRail;
    protected final java.util.concurrent.ConcurrentHashMap<String, Integer> activeSessionIds =
            new java.util.concurrent.ConcurrentHashMap<>();

    // Stream bookkeeping
    protected volatile String streamContentRunKind;
    protected volatile String streamRoundKindLatch;
    protected volatile boolean streamRoundOutputEnded;
    protected volatile String streamRoundVisibleText = "";

    // Session tasks
    protected final Map<String, Set<Object>> sessionAgentTasks = new ConcurrentHashMap<>();

    // Rails continued
    protected Object taskPlanningRail;
    protected Object contextAssembleRail;
    protected volatile String contextAssembleMode;
    protected Object contextProcessorRail;
    protected Object runtimePromptRail;
    protected Object responsePromptRail;
    protected Object securityRail;
    protected Object memoryRail;
    protected Object externalMemoryRail;
    protected volatile boolean externalMemoryRailRegistered;
    protected volatile String memoryEmbeddingFingerprint = "";
    protected volatile String lastMode;
    protected volatile String lastSubMode;
    protected volatile Object memoryReindexTask;
    protected Object modelAnomalyDetectionRail;
    protected Object heartbeatRail;
    protected Object skillEvolutionRail;
    protected Object evolutionInterruptRail;
    protected Object skillCreateRail;
    protected Object subagentRail;
    protected Object askUserRail;
    protected Object permissionRail;
    protected Object avatarRail;
    protected Object memoryForbiddenRail;
    protected volatile Object toolCards;
    protected final Set<Object> evolutionWatcherTasks = new CopyOnWriteArraySet<>();
    protected volatile Object sysOperation;
    protected volatile Object sysOperationCard;
    protected final List<String> retainedSysOperationIds = new CopyOnWriteArrayList<>();
    protected volatile Object visionModelConfig;
    protected volatile Object audioModelConfig;
    protected volatile boolean videoModelConfigFlag;
    protected volatile boolean imageGenModelConfigFlag;
    protected final List<Object> visionTools = new CopyOnWriteArrayList<>();
    protected final List<Object> audioTools = new CopyOnWriteArrayList<>();
    protected final Map<String, Object> instanceOverrides = new ConcurrentHashMap<>();
    protected volatile boolean isSessionScopedAdapter;
    protected volatile String parentSessionId;
    protected volatile boolean rootInstanceRequested;
    protected volatile Object rootInstanceLock;
    protected final Map<String, JiuWenSwarmDeepAdapter> sessionAdapters = new ConcurrentHashMap<>();
    protected final Map<String, Object> sessionAdapterLocks = new ConcurrentHashMap<>();
    protected final Map<String, Double> sessionAdapterLastUsed = new ConcurrentHashMap<>();
    protected volatile int sessionAdapterConfigVersion;
    protected final Map<String, Integer> sessionAdapterVersions = new ConcurrentHashMap<>();
    protected final Map<String, Object> sessionAdapterReloadFailures = new ConcurrentHashMap<>();
    protected volatile Map<String, Object> pendingSessionReloadConfigBase;
    protected volatile Map<String, Object> pendingSessionReloadEnvOverrides;
    protected volatile Map<String, Object> sessionInstanceConfig;
    protected volatile String sessionInstanceMode = "agent";
    protected volatile String sessionInstanceSubMode;

    // Multimodal / paid search / symphony / skill retrieval
    protected volatile boolean xiaoyiPhoneToolsRegistered;
    protected volatile boolean paidSearchRegistered;
    protected volatile Object paidSearchTool;
    protected final List<Object> symphonyTools = new CopyOnWriteArrayList<>();
    protected volatile boolean symphonyToolsRegistered;
    protected volatile Object symphonyOrchestrationRail;
    protected volatile boolean skillRetrievalToolsRegistered;
    protected final List<Object> skillRetrievalTools = new CopyOnWriteArrayList<>();
    protected volatile Object skillRetrievalPromptRail;
    protected volatile Object skillManager;
    protected volatile Object a2xClient;
    protected final Map<String, Object> a2xConfig = new ConcurrentHashMap<>();
    protected volatile String a2xBlankServiceId = "";
    protected volatile String a2xBlankDataset = "";

    // Cron / git
    protected final Object cronRuntime = new Object(); // mirrors CronRuntimeBridge()
    protected final Object runtimeCronToolContext = new Object();
    protected volatile String cronToolsRegisteredLanguage;
    protected final Map<String, Object> sessionGitSnapshots = new ConcurrentHashMap<>();
    protected volatile Boolean isProactiveMemory;
    protected final Map<String, Object> modelCache = new ConcurrentHashMap<>();
    protected final Map<String, List<String>> modelNameToKeys = new ConcurrentHashMap<>();
    protected volatile String systemPromptCache;
    // Placeholder for the system-prompt builder; the cache is invalidated
    // whenever project context changes (CLAUDE.md, skills, etc.).
    protected volatile long systemPromptCachedAt = 0L;

    // Streaming state
    protected volatile Object activeUserTurn;
    protected volatile Object activeToolGroup;
    protected volatile Object goalObject;
    protected volatile Object goalAction;
    protected volatile int goalRoundCounter;
    protected volatile int goalStreamSuppressCount;
    protected final AtomicInteger scratchCounter = new AtomicInteger(0);

    // Reload fingerprint bookkeeping
    protected volatile String lastModelReloadFingerprint;
    protected volatile String lastSystemPromptReloadFingerprint;
    protected volatile String lastMcpReloadFingerprint;
    protected volatile String lastSkillReloadFingerprint;
    protected volatile String lastPackageReloadFingerprint;
    protected volatile String lastEnvOverridesFingerprint;

    // Default to true so a fresh adapter matches Python's uninitialized state
    // where the next reload will refresh.
    protected volatile boolean mcpReloadSuppressed;
    protected volatile boolean reloadInProgress;

    // A2X registry
    protected final Set<String> registeredMcpServerIds = ConcurrentHashMap.newKeySet();
    protected final Map<String, Object> registeredMcpServers = new ConcurrentHashMap<>();

    // Subagent / dispatched tasks
    protected final Set<Object> dispatchedTasks = new CopyOnWriteArraySet<>();

    // Tool cards (initial)
    protected final List<Object> toolCardList = new CopyOnWriteArrayList<>();

    // Runtime config
    protected volatile String dreamingMode = "agent";
    protected volatile String skillMode;

    // Workspace + checkpoint
    protected final Object checkpointLock = new Object();
    protected volatile boolean checkpointLoaded;
    private final ExecutorService streamExecutor;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Object lifecycleLock = new Object();
    private volatile ServeOrchestrator orchestrator;
    private volatile AgentHandler ownedHandler;
    private volatile CompletableFuture<Object> initializationFuture;

    public JiuWenSwarmDeepAdapter() {
        this(null);
    }

    /** Create an adapter bound to an application-owned Agent Runtime orchestrator. */
    public JiuWenSwarmDeepAdapter(ServeOrchestrator orchestrator) {
        this.configBaseCache = new HashMap<>();
        this.toolCardList.clear();
        this.toolCards = null;
        this.skillManager = null;
        this.orchestrator = orchestrator;
        this.streamExecutor = Executors.newFixedThreadPool(4, streamThreadFactory());
    }

    // ─── AgentAdapter public contract ──────────────────────────────────────

    @Override
    public Object getInstance() {
        return instance;
    }

    @Override
    public CompletableFuture<Object> ensureInstance() {
        ensureOpen();
        Object current = instance;
        if (current != null) {
            return CompletableFuture.completedFuture(current);
        }
        synchronized (lifecycleLock) {
            if (instance != null) {
                return CompletableFuture.completedFuture(instance);
            }
            if (initializationFuture != null && !initializationFuture.isDone()) {
                return initializationFuture;
            }
            rootInstanceRequested = true;
            Map<String, Object> config = new LinkedHashMap<>(configBaseCache);
            String mode = lastMode == null ? sessionInstanceMode : lastMode;
            String subMode = lastSubMode == null ? sessionInstanceSubMode : lastSubMode;
            CompletableFuture<Object> created = createInstance(config, defaultText(mode, "agent"), subMode)
                    .thenApply(ignored -> {
                        Object initialized = instance;
                        if (initialized == null) {
                            throw new AgentAdapterException("ADAPTER_INITIALIZATION_FAILED",
                                    "Adapter initialization completed without an SDK agent");
                        }
                        return initialized;
                    });
            initializationFuture = created;
            created.whenComplete((ignored, error) -> clearInitializationFuture(created));
            return created;
        }
    }

    private void clearInitializationFuture(CompletableFuture<Object> completed) {
        synchronized (lifecycleLock) {
            if (initializationFuture == completed) {
                initializationFuture = null;
            }
        }
    }

    /**
     * Initialise the underlying SDK agent. Real body: builds a
     * {@link com.openjiuwen.service.app.config.llm.ResolvedLlmConfig}
     * from the supplied config map, then delegates to
     * {@link com.openjiuwen.swarm.server.agent.SwarmAgentFactory#build}
     * which calls {@code HarnessFactory.createDeepAgent} and assembles
     * the standard rails + tools (RuntimePromptRail,
     * ResponsePromptRail, SecurityRail, SkillUseRail,
     * SysOperationRail, plus the default tool registry).
     *
     * <p>The constructed {@code DeepAgent} is stored as
     * {@code this.instance} (declared as {@code Object} to avoid a
     * hard compile-time dependency on the agent-core classes from
     * the interface declaration; the runtime side already depends
     * on agent-core so the cast is safe).</p>
     */
    @Override
    public CompletableFuture<Void> createInstance(Map<String, Object> config, String mode, String subMode) {
        return CompletableFuture.runAsync(() -> {
            ensureOpen();
            try {
                String resolvedMode = mode == null || mode.isBlank() ? "agent" : mode;
                com.openjiuwen.service.app.config.llm.ResolvedLlmConfig llm =
                        buildLlmConfig(config, resolvedMode);
                List<Object> rails = buildRails(config, resolvedMode);
                List<Object> tools = buildTools(config, resolvedMode);
                List<Object> subagents = buildSubagents(config, resolvedMode);
                java.nio.file.Path workspace = resolveWorkspace(config);
                Object agent = com.openjiuwen.swarm.server.agent.SwarmAgentFactory.build(
                        AGENT_CARD_ID,
                        resolvedMode.equals("code") ? "JiuwenSwarm Code agent" : "JiuwenSwarm Deep agent",
                        resolvedMode.equals("code")
                                ? "Code-mode JiuwenSwarm agent"
                                : "JiuwenSwarm Deep agent",
                        llm,
                        rails,
                        List.of(),
                        tools,
                        subagents,
                        true,
                        workspace);
                AgentHandler handler = PooledAgentHandler.wrap(agent instanceof DeepAgent deepAgent
                        ? new HistoryAwareCoreAgentHandler(deepAgent)
                        : new com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler(agent));
                handler.start();
                synchronized (lifecycleLock) {
                    closeOwnedHandler();
                    this.instance = agent;
                    this.ownedHandler = handler;
                    this.orchestrator = new DefaultServeOrchestrator(handler, new ActiveStreamRegistry());
                    this.configBaseCache = config == null ? new HashMap<>() : new HashMap<>(config);
                }
                this.lastMode = resolvedMode;
                this.lastSubMode = subMode;
                this.workspaceDir = workspace.toString();
                LOG.info("[JiuWenSwarmDeepAdapter] createInstance: mode={} subMode={} instance={}",
                        resolvedMode, subMode, agent.getClass().getSimpleName());
            } catch (Exception ex) {
                throw new AgentAdapterException("ADAPTER_INITIALIZATION_FAILED",
                        "Deep adapter initialization failed", ex);
            }
        });
    }

    /**
     * Build the per-mode rail list. Subclasses override this to
     * inject mode-specific rails (e.g. {@code LspRail} for code
     * mode, {@code ProjectMemoryRail} for plan mode, etc.). The
     * base implementation returns the standard 5 rails shared by
     * all modes: RuntimePromptRail, ResponsePromptRail,
     * SecurityRail, SysOperationRail, SkillUseRail.
     */
    protected List<Object> buildRails(Map<String, Object> config, String mode) {
        List<Object> result = new java.util.ArrayList<>();
        result.add(new com.openjiuwen.swarm.server.agent.prompt.RuntimePromptRail());
        result.add(new com.openjiuwen.swarm.server.agent.prompt.ResponsePromptRail());
        result.add(new com.openjiuwen.harness.rails.SysOperationRail());
        result.add(new com.openjiuwen.harness.rails.security.SecurityRail());
        String workspacePath = com.openjiuwen.swarm.common.Paths
                .getAgentWorkspaceDir().toAbsolutePath().normalize().toString();
        List<String> skillDirs = List.of(
                com.openjiuwen.swarm.common.Paths.getAgentSkillsDir()
                        .toAbsolutePath().normalize().toString());
        result.add(new com.openjiuwen.harness.rails.skills.SkillUseRail(skillDirs, "all"));
        return result;
    }

    /** Build the runtime tool list from the deterministic first-party registry. */
    protected List<Object> buildTools(Map<String, Object> config, String mode) {
        java.nio.file.Path workspace = resolveWorkspace(config);
        return new ArrayList<>(com.openjiuwen.swarm.agents.tools.SwarmToolRegistry.defaults().build(
                new com.openjiuwen.swarm.agents.tools.SwarmToolContext(workspace,
                        com.openjiuwen.swarm.agents.tools.SwarmToolRuntimeBindings.none())));
    }

    /** Resolve an explicitly selected project workspace, with the legacy agent workspace as fallback. */
    protected java.nio.file.Path resolveWorkspace(Map<String, Object> config) {
        Map<String, Object> values = config == null ? Map.of() : config;
        String configured = strOr(values.get("project_dir"), strOr(values.get("workspace_dir"), ""));
        java.nio.file.Path fallback = com.openjiuwen.swarm.common.Paths.getAgentWorkspaceDir()
                .toAbsolutePath().normalize();
        if (configured.isBlank()) {
            return fallback;
        }
        try {
            java.nio.file.Path candidate = java.nio.file.Path.of(configured.strip());
            if (!candidate.isAbsolute() || java.nio.file.Files.isSymbolicLink(candidate)
                    || !java.nio.file.Files.isDirectory(candidate, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                throw new AgentAdapterException("INVALID_WORKSPACE",
                        "project_dir must be an existing normal directory");
            }
            return candidate.toRealPath();
        } catch (java.io.IOException | SecurityException error) {
            throw new AgentAdapterException("INVALID_WORKSPACE", "project_dir cannot be resolved", error);
        }
    }

    /** Build optional public Agent Runtime subagent specifications. */
    protected List<Object> buildSubagents(Map<String, Object> config, String mode) {
        return List.of();
    }

    /**
     * Build a {@code ResolvedLlmConfig} from the supplied config map.
     * The Python side reads these fields out of {@code config.a2ui} /
     * {@code config.models.default}; the Java port accepts them flat
     * in the top-level map with sensible defaults when missing.
     */
    @SuppressWarnings("unchecked")
    protected com.openjiuwen.service.app.config.llm.ResolvedLlmConfig buildLlmConfig(
            Map<String, Object> config, String mode) {
        Map<String, Object> raw = config == null ? Map.of() : config;
        // Allow nested {"models": {"default": {...}}} or flat.
        Object defaultObj = raw.get("default");
        Map<String, Object> base = defaultObj instanceof Map
                ? (Map<String, Object>) defaultObj : raw;
        String provider = strOr(base.get("provider"), strOr(raw.get("provider"), "openai"));
        String apiKey = strOr(base.get("api_key"), strOr(raw.get("api_key"), ""));
        String apiBase = strOr(base.get("api_base"),
                strOr(raw.get("api_base"), "https://api.openai.com/v1"));
        String modelName = strOr(base.get("model_name"),
                strOr(raw.get("model_name"),
                        mode.equals("code") ? "gpt-4" : "gpt-4o-mini"));
        boolean sslVerify = boolOr(base.get("verify_ssl"), boolOr(raw.get("verify_ssl"), true));
        double temperature = doubleOr(base.get("temperature"), doubleOr(raw.get("temperature"), 0.2));
        double topP = doubleOr(base.get("top_p"), doubleOr(raw.get("top_p"), 0.95));
        int contextWindowLimit = intOr(base.get("context_window_limit"),
                intOr(raw.get("context_window_limit"), 128_000));
        int maxIterations = intOr(base.get("max_iterations"),
                intOr(raw.get("max_iterations"), 25));
        long timeoutSec = longOr(base.get("timeout"),
                longOr(raw.get("timeout"), 600));
        String systemPrompt = strOr(base.get("system_prompt"),
                strOr(raw.get("system_prompt"), ""));
        return com.openjiuwen.service.app.config.llm.ResolvedLlmConfig.builder()
                .provider(provider)
                .apiKey(apiKey)
                .apiBase(apiBase)
                .modelName(modelName)
                .sslVerify(sslVerify)
                .systemPrompt(systemPrompt)
                .temperature(temperature)
                .topP(topP)
                .timeout(java.time.Duration.ofSeconds(timeoutSec))
                .contextWindowLimit(contextWindowLimit)
                .maxIterations(maxIterations)
                .build();
    }

    private static String strOr(Object o, String def) {
        return o == null ? def : String.valueOf(o);
    }

    private static boolean boolOr(Object o, boolean def) {
        if (o instanceof Boolean b) {
            return b;
        }
        if (o == null) {
            return def;
        }
        String s = String.valueOf(o).strip().toLowerCase();
        if (s.equals("true") || s.equals("1") || s.equals("yes")) {
            return true;
        }
        if (s.equals("false") || s.equals("0") || s.equals("no")) {
            return false;
        }
        return def;
    }

    private static double doubleOr(Object o, double def) {
        if (o instanceof Number n) {
            return n.doubleValue();
        }
        if (o == null) {
            return def;
        }
        try {
            return Double.parseDouble(String.valueOf(o).trim());
        } catch (NumberFormatException ex) {
            return def;
        }
    }

    private static int intOr(Object o, int def) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        if (o == null) {
            return def;
        }
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException ex) {
            return def;
        }
    }

    private static long longOr(Object o, long def) {
        if (o instanceof Number n) {
            return n.longValue();
        }
        if (o == null) {
            return def;
        }
        try {
            return Long.parseLong(String.valueOf(o).trim());
        } catch (NumberFormatException ex) {
            return def;
        }
    }

    @Override
    public CompletableFuture<Void> reloadAgentConfig(Map<String, Object> configBase,
                                                      Map<String, Object> envOverrides,
                                                      String targetSessionId) {
        Map<String, Object> merged = new LinkedHashMap<>();
        if (configBase != null) {
            merged.putAll(configBase);
        } else {
            merged.putAll(configBaseCache);
        }
        if (envOverrides != null) {
            merged.putAll(envOverrides);
        }
        return createInstance(merged, lastMode == null ? "agent" : lastMode, lastSubMode);
    }

    /**
     * Process a single non-streaming request. Real body: lazily
     * ensures the agent is initialised, then calls
     * {@code DeepAgent.invoke(inputs)} and translates the
     * agent-core result {@code Map} into an
     * {@link AgentResponse}.
     *
     * <p>The agent-core {@code invoke(Map)} return is opaque — its
     * concrete schema lives in the deep-agent SDK. The Java port
     * maps the well-known fields ({@code content},
     * {@code tool_calls}, {@code reasoning}, {@code usage},
     * {@code finish_reason}, etc.) into
     * {@link AgentResponse#payload} /
     * {@link AgentResponse#metadata}; anything not recognised
     * lands in {@code metadata.extras} for the Web gateway /
     * e2a dispatcher to forward as-is.</p>
     */
    @Override
    public CompletableFuture<AgentResponse> processMessageImpl(
            AgentRequest request, Map<String, Object> inputs) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                ServeOrchestrator runtime = requireOrchestrator();
                QueryResponse response = runtime.query(toServeRequest(request, inputs, false));
                return toAgentResponse(response == null ? null : response.getResult(), request);
            } catch (Exception ex) {
                LOG.warn("[JiuWenSwarmDeepAdapter] processMessageImpl failed: {}",
                        SensitiveDataFilter.sanitize(ex.getMessage()));
                return errorResponse(request, errorCode(ex), safeMessage(ex));
            }
        });
    }

    /**
     * Translate the agent-core invoke result Map into an
     * {@link AgentResponse}. The agent-core result is treated as
     * opaque; known top-level fields are mapped into
     * {@code payload} (text content) and {@code metadata}
     * (tool_calls / reasoning / usage / finish_reason), the rest
     * goes into {@code metadata.extras}.
     */
    private AgentResponse toAgentResponse(Object rawResult, AgentRequest request) {
        Map<String, Object> result = asMap(rawResult);
        Map<String, Object> payload = new HashMap<>();
        Map<String, Object> metadata = new HashMap<>();
        if (rawResult == null) {
            payload.put("content", "");
            return buildResponse(request, true, payload, metadata);
        }
        Object content = result.get("content");
        if (content != null) {
            payload.put("content", content);
        } else {
            payload.put("content", "");
        }
        for (String key : new String[]{
                "tool_calls", "tool_call_id", "reasoning", "usage",
                "finish_reason", "role", "name", "tool_call"}) {
            if (result.containsKey(key)) {
                metadata.put(key, result.get(key));
            }
        }
        Map<String, Object> extras = new HashMap<>();
        for (Map.Entry<String, Object> e : result.entrySet()) {
            if (metadata.containsKey(e.getKey())) {
                continue;
            }
            if ("content".equals(e.getKey())) {
                continue;
            }
            extras.put(e.getKey(), e.getValue());
        }
        if (!extras.isEmpty()) {
            metadata.put("extras", extras);
        }
        return buildResponse(request, true, payload, metadata);
    }

    private AgentResponse buildResponse(AgentRequest request, boolean ok,
                                        Map<String, Object> payload,
                                        Map<String, Object> metadata) {
        AgentResponse resp = new AgentResponse(
                request == null ? null : request.getRequestId(),
                request == null ? null : request.getChannelId());
        resp.setOk(ok);
        resp.setPayload(payload == null ? Map.of() : payload);
        resp.setMetadata(metadata == null ? Map.of() : metadata);
        return resp;
    }

    private AgentResponse errorResponse(AgentRequest request, String code, String message) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("content", "");
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("code", code);
        metadata.put("error", message == null ? "" : message);
        return buildResponse(request, false, payload, metadata);
    }

    @Override
    public Object processMessageStreamImpl(AgentRequest request, Map<String, Object> inputs) {
        StreamBridge bridge = new StreamBridge(request, inputs);
        bridge.start();
        Spliterator<AgentResponseChunk> spliterator = new Spliterators.AbstractSpliterator<>(
                Long.MAX_VALUE, Spliterator.ORDERED | Spliterator.NONNULL) {
            @Override
            public boolean tryAdvance(Consumer<? super AgentResponseChunk> action) {
                StreamItem item = bridge.take();
                if (item.error() != null) {
                    throw item.error();
                }
                if (item.end()) {
                    return false;
                }
                action.accept(item.chunk());
                return true;
            }
        };
        return StreamSupport.stream(spliterator, false).onClose(bridge::cancel);
    }

    @Override
    public void streamMessage(AgentRequest request, Map<String, Object> inputs,
                              AgentAdapterStreamObserver observer) {
        Objects.requireNonNull(observer, "observer");
        ServeOrchestrator runtime;
        try {
            runtime = requireOrchestrator();
        } catch (AgentAdapterException error) {
            observer.onError(error);
            return;
        }
        String sessionId = sessionId(request, inputs);
        activeSessionIds.merge(sessionId, 1, Integer::sum);
        QueryChunkEventMapper mapper = new QueryChunkEventMapper();
        AtomicBoolean terminal = new AtomicBoolean();
        try {
            runtime.streamQuery(toServeRequest(request, inputs, true), new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                if (terminal.get() || isCancelled()) {
                    return;
                }
                if (QueryChunk.TYPE_ERROR.equals(chunk.getType())) {
                    emitFailure("AGENT_STREAM_ERROR", QueryChunkEventMapper.extractText(chunk.getData()));
                    return;
                }
                if (QueryChunk.TYPE_INTERRUPT.equals(chunk.getType())) {
                    observer.onNext(responseChunk(request, interruptPayload(chunk.getData()), false));
                    return;
                }
                mapper.visibleEvents(chunk).forEach(event -> observer.onNext(responseChunk(request, event, false)));
            }

            @Override
            public void onError(Throwable error) {
                emitFailure(errorCode(error), safeMessage(error));
            }

            @Override
            public void onComplete() {
                if (!terminal.compareAndSet(false, true)) {
                    return;
                }
                observer.onNext(responseChunk(request, mapper.finalEvent(isCancelled()), true));
                activeSessionIds.remove(sessionId);
                observer.onComplete();
            }

            @Override
            public boolean isCancelled() {
                return observer.isCancelled();
            }

            private void emitFailure(String code, String message) {
                if (!terminal.compareAndSet(false, true)) {
                    return;
                }
                observer.onNext(responseChunk(request, mapper.errorEvent(code, message), false));
                observer.onNext(responseChunk(request, mapper.finalEvent(isCancelled()), true));
                activeSessionIds.remove(sessionId);
                observer.onComplete();
            }
            });
        } catch (RuntimeException error) {
            activeSessionIds.remove(sessionId);
            observer.onError(error instanceof AgentAdapterException adapterError
                    ? adapterError : new AgentAdapterException(errorCode(error), safeMessage(error), error));
        }
    }

    @Override
    public CompletableFuture<AgentResponse> processInterrupt(AgentRequest request) {
        return CompletableFuture.supplyAsync(() -> {
            String sessionId = sessionId(request, Map.of());
            requireOrchestrator().cancelActive(sessionId);
            return controlResponse(request, "cancelled", sessionId);
        });
    }

    @Override
    public CompletableFuture<AgentResponse> handleUserAnswer(AgentRequest request) {
        Map<String, Object> inputs = request == null || request.getParams() == null
                ? Map.of() : request.getParams();
        return processMessageImpl(request, inputs);
    }

    @Override
    public CompletableFuture<AgentResponse> handleSwarmflowReply(AgentRequest request) {
        return CompletableFuture.failedFuture(new AgentAdapterException("CAPABILITY_NOT_AVAILABLE",
                "Swarmflow replies require the Phase 6 team runtime"));
    }

    @Override
    public CompletableFuture<AgentResponse> handleHeartbeat(AgentRequest request) {
        Map<String, Object> inputs = request == null || request.getParams() == null
                ? Map.of() : request.getParams();
        return processMessageImpl(request, inputs);
    }

    @Override
    public CompletableFuture<Map<String, Object>> compact(String sessionId, Map<String, Object> options) {
        return CompletableFuture.failedFuture(new AgentAdapterException("CAPABILITY_NOT_AVAILABLE",
                "Agent Runtime Java does not expose context compaction yet"));
    }

    @Override
    public CompletableFuture<Void> reset(String sessionId) {
        return CompletableFuture.runAsync(() -> requireOrchestrator().resetConversation(required(sessionId,
                "sessionId")));
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        ServeOrchestrator runtime = orchestrator;
        activeSessionIds.keySet().forEach(runtime == null ? ignored -> { } : runtime::cancelActive);
        activeSessionIds.clear();
        streamExecutor.shutdownNow();
        synchronized (lifecycleLock) {
            closeOwnedHandler();
            orchestrator = null;
            instance = null;
            initializationFuture = null;
        }
    }

    private ServeOrchestrator requireOrchestrator() {
        ensureOpen();
        ServeOrchestrator runtime = orchestrator;
        if (runtime == null) {
            throw new AgentAdapterException("ADAPTER_NOT_INITIALIZED",
                    "Create the adapter instance or inject a ServeOrchestrator before execution");
        }
        return runtime;
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new AgentAdapterException("ADAPTER_CLOSED", "Agent adapter is closed");
        }
    }

    private void closeOwnedHandler() {
        AgentHandler handler = ownedHandler;
        ownedHandler = null;
        if (handler != null) {
            handler.stop();
        }
    }

    private static ServeRequest toServeRequest(AgentRequest request, Map<String, Object> inputs, boolean stream) {
        Map<String, Object> values = inputs == null ? Map.of() : inputs;
        ServeRequest serve = new ServeRequest();
        serve.setConversationId(sessionId(request, values));
        serve.setUserId(request == null ? "anonymous" : defaultText(request.getUserId(), "anonymous"));
        serve.setTenantId(serve.getUserId());
        serve.setStream(stream);
        Object messages = values.get("messages");
        if (messages instanceof List<?> list) {
            serve.setMessages(messageList(list));
        } else {
            Object query = values.containsKey("query") ? values.get("query") : values.get("content");
            if (query == null && request != null && request.getParams() != null) {
                query = request.getParams().containsKey("query")
                        ? request.getParams().get("query") : request.getParams().get("content");
            }
            Object prompt = query == null ? "" : query;
            Object parsedTurn = values.get(UserTurn.TEAM_USER_TURN_KEY);
            if (parsedTurn instanceof UserTurn.UserTurnRec turn) {
                prompt = UserTurn.render(turn.withText(prompt));
            } else if (request != null) {
                prompt = UserTurn.render(UserTurn.fromRequest(request).withText(prompt));
            }
            serve.setMessages(List.of(Map.of("role", "user", "content", prompt)));
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (request != null && request.getMetadata() != null) {
            metadata.putAll(request.getMetadata());
        }
        metadata.put("request_id", request == null ? "" : defaultText(request.getRequestId(), ""));
        metadata.put("channel_id", request == null ? "default" : defaultText(request.getChannelId(), "default"));
        copyMetadata(values, metadata, "mode", "sub_mode", "project_id", "project_dir", "workspace_dir");
        serve.setMetadata(metadata);
        attachMultimodalImageMetadata(serve, request, values);
        return serve;
    }

    /**
     * Carry the request's stored image attachments on the latest ServeRequest user
     * message so the runtime forwards them to the agent invoke extras, where
     * {@code MultimodalImageRail} picks them up.
     *
     * <p>Translates Python's {@code _prepare_multimodal_image_inputs}: the adapter
     * extracts image files from the request params ({@code media_items} plus
     * {@code files.uploaded_images}) and binds them to the current turn. Java has no
     * per-task ContextVar, so the records ride on the last user message metadata
     * instead; the runtime copies the ServeRequest messages into the invoke extras.
     */
    private static void attachMultimodalImageMetadata(ServeRequest serve, AgentRequest request,
            Map<String, Object> values) {
        List<Map<String, Object>> imageFiles =
                UserPromptBuilder.extractMultimodalImageFiles(request == null ? null : request.getParams());
        if (imageFiles.isEmpty()) {
            imageFiles = UserPromptBuilder.extractMultimodalImageFiles(values);
        }
        if (imageFiles.isEmpty()) {
            return;
        }
        if (UserPromptBuilder.attachImageFilesToLastUserMessage(serve.getMessages(), imageFiles)) {
            LOG.info("[JiuWenSwarmDeepAdapter] Prepared {} image attachment(s) "
                    + "for Core multimodal model-call injection", imageFiles.size());
        }
    }

    private static List<Map<String, Object>> messageList(List<?> values) {
        List<Map<String, Object>> messages = new ArrayList<>();
        for (Object value : values) {
            if (value instanceof Map<?, ?> source) {
                Map<String, Object> message = new LinkedHashMap<>();
                source.forEach((key, item) -> message.put(String.valueOf(key), item));
                messages.add(message);
            }
        }
        return messages;
    }

    private static void copyMetadata(Map<String, Object> source, Map<String, Object> target, String... keys) {
        for (String key : keys) {
            if (source.get(key) != null) {
                target.put(key, source.get(key));
            }
        }
    }

    private static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> source) {
            Map<String, Object> result = new LinkedHashMap<>();
            source.forEach((key, item) -> result.put(String.valueOf(key), item));
            return result;
        }
        return value == null ? Map.of() : Map.of("content", String.valueOf(value));
    }

    private static AgentResponseChunk responseChunk(AgentRequest request, Map<String, Object> payload,
                                                    boolean complete) {
        AgentResponseChunk chunk = new AgentResponseChunk(request == null ? null : request.getRequestId(),
                request == null ? null : request.getChannelId());
        chunk.setPayload(Collections.unmodifiableMap(new LinkedHashMap<>(payload)));
        chunk.setComplete(complete);
        return chunk;
    }

    private AgentResponse controlResponse(AgentRequest request, String action, String sessionId) {
        return buildResponse(request, true, Map.of("action", action, "session_id", sessionId), Map.of());
    }

    private static Map<String, Object> interruptPayload(Object value) {
        Map<String, Object> result = new LinkedHashMap<>(asMap(value));
        if (!result.containsKey("event_type")) {
            result.put("event_type", "chat.approval_required");
        }
        return result;
    }

    private static String sessionId(AgentRequest request, Map<String, Object> inputs) {
        String fromRequest = request == null ? "" : defaultText(request.getSessionId(), "");
        if (!fromRequest.isEmpty()) {
            return fromRequest;
        }
        String fromInputs = inputs == null ? "" : defaultText(inputs.get("session_id"), "");
        if (!fromInputs.isEmpty()) {
            return fromInputs;
        }
        throw new AgentAdapterException("BAD_REQUEST", "session_id is required");
    }

    private static String defaultText(Object value, String fallback) {
        String normalized = value == null ? "" : String.valueOf(value).strip();
        return normalized.isEmpty() ? fallback : normalized;
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new AgentAdapterException("BAD_REQUEST", field + " is required");
        }
        return value.strip();
    }

    private static String errorCode(Throwable error) {
        return error instanceof AgentAdapterException adapterError
                ? adapterError.code() : "AGENT_EXECUTION_ERROR";
    }

    private static String safeMessage(Throwable error) {
        String message = error == null || error.getMessage() == null
                ? "Agent execution failed" : error.getMessage();
        return SensitiveDataFilter.sanitize(message);
    }

    private static ThreadFactory streamThreadFactory() {
        return runnable -> {
            Thread thread = new Thread(runnable,
                    "jiuwenswarm-adapter-stream-" + STREAM_THREAD_SEQUENCE.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    private final class StreamBridge implements AgentAdapterStreamObserver {
        private final AgentRequest request;
        private final Map<String, Object> inputs;
        private final BlockingQueue<StreamItem> queue = new ArrayBlockingQueue<>(STREAM_BUFFER_CAPACITY);
        private final AtomicBoolean cancelled = new AtomicBoolean();

        private StreamBridge(AgentRequest request, Map<String, Object> inputs) {
            this.request = request;
            this.inputs = inputs;
        }

        private void start() {
            streamExecutor.execute(() -> streamMessage(request, inputs, this));
        }

        private StreamItem take() {
            try {
                return queue.take();
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                return StreamItem.failure(new AgentAdapterException("STREAM_INTERRUPTED",
                        "Interrupted while consuming the agent stream", error));
            }
        }

        private void cancel() {
            if (cancelled.compareAndSet(false, true)) {
                String id = request == null ? "" : request.getSessionId();
                if (id != null && !id.isBlank() && orchestrator != null) {
                    orchestrator.cancelActive(id);
                }
            }
        }

        @Override
        public void onNext(AgentResponseChunk chunk) {
            put(StreamItem.chunk(chunk));
        }

        @Override
        public void onError(AgentAdapterException error) {
            put(StreamItem.failure(error));
            put(StreamItem.endItem());
        }

        @Override
        public void onComplete() {
            put(StreamItem.endItem());
        }

        @Override
        public boolean isCancelled() {
            return cancelled.get();
        }

        private void put(StreamItem item) {
            try {
                queue.put(item);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                cancelled.set(true);
            }
        }
    }

    private record StreamItem(AgentResponseChunk chunk, AgentAdapterException error, boolean end) {
        private static StreamItem chunk(AgentResponseChunk value) {
            return new StreamItem(value, null, false);
        }

        private static StreamItem failure(AgentAdapterException value) {
            return new StreamItem(null, value, false);
        }

        private static StreamItem endItem() {
            return new StreamItem(null, null, true);
        }
    }

    // ─── Read-only accessors (Java idiom for testing the state) ────────────

    /** @return the agent name configured on this adapter, never {@code null} */
    public String getAgentName() {
        return agentName;
    }

    /** @return the working directory configured for the DeepAgent */
    public String getWorkspaceDir() {
        return workspaceDir;
    }

    /** @return the project dir bound at create_instance time, or {@code null} */
    public String getProjectDir() {
        return projectDir;
    }

    /** @return {@code true} when this is a code-mode subclass instance */
    public boolean isCodeAgent() {
        return isCodeAgent;
    }

    /** @return the agent card id constant used for the root DeepAgent */
    public String getAgentCardId() {
        return AGENT_CARD_ID;
    }

    /** @return live count of session ids currently executing on this adapter */
    public int activeSessionCount() {
        return activeSessionIds.size();
    }
}
