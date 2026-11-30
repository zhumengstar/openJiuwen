/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.e2a;

import com.openjiuwen.core.context.context.ContextUtils;
import com.openjiuwen.swarm.server.designer.chat.DesignerChatObserver;
import com.openjiuwen.swarm.server.designer.chat.DesignerChatRequest;
import com.openjiuwen.swarm.server.designer.chat.DesignerChatService;
import com.openjiuwen.swarm.server.designer.rpc.DesignerCallContext;
import com.openjiuwen.swarm.server.designer.rpc.DesignerRpcFacade;
import com.openjiuwen.swarm.server.designer.rpc.DesignerRpcResult;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.lifecycle.AgentReadiness;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.ServeOrchestrator;
import com.openjiuwen.swarm.agents.harness.common.prompt.UserPromptBuilder;
import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.common.e2a.WireCodec;
import com.openjiuwen.swarm.common.ModelConfiguration;
import com.openjiuwen.swarm.common.ModelConfiguration.ModelProfile;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.common.project.ProjectDiffService;
import com.openjiuwen.swarm.common.project.ProjectGitException;
import com.openjiuwen.swarm.common.project.ProjectMetadata;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;
import com.openjiuwen.swarm.common.session.HistoryPage;
import com.openjiuwen.swarm.common.session.HistoryRecord;
import com.openjiuwen.swarm.common.session.SessionCreateRequest;
import com.openjiuwen.swarm.common.session.SessionCreateResult;
import com.openjiuwen.swarm.common.session.SessionContextUsage;
import com.openjiuwen.swarm.common.session.SessionMetadata;
import com.openjiuwen.swarm.common.session.SessionStore;
import com.openjiuwen.swarm.server.agent.prompt.RuntimePromptContext;
import com.openjiuwen.swarm.server.agent.prompt.RuntimePromptContextRegistry;
import com.openjiuwen.swarm.server.agent.prompt.SwarmPromptTemplates;
import com.openjiuwen.swarm.server.runtime.agent_adapter.UserTurn;
import com.openjiuwen.swarm.server.runtime.agent_adapter.UserTurn.UserTurnRec;
import com.openjiuwen.swarm.server.runtime.agent_adapter.SlashCommandService;
import com.openjiuwen.swarm.server.runtime.agent_adapter.SlashCommandService.AuthorizationDecision;
import com.openjiuwen.swarm.server.runtime.agent_adapter.SlashCommandService.CommandRequest;
import com.openjiuwen.swarm.server.runtime.evolution.EvolutionApplier;
import com.openjiuwen.swarm.server.runtime.evolution.EvolutionWorkflowService;
import com.openjiuwen.swarm.server.runtime.evolution.FileEvolutionWorkflowStore;
import com.openjiuwen.swarm.server.runtime.skill.SkillCatalog;
import com.openjiuwen.swarm.server.runtime.skill.SkillManager;
import com.openjiuwen.swarm.server.team.TeamBindingStore;
import com.openjiuwen.swarm.server.team.TeamControlService;
import com.openjiuwen.swarm.server.team.TeamConversationService;
import com.openjiuwen.swarm.server.team.TeamEntityStore;
import com.openjiuwen.swarm.server.team.TeamHistoryService;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.socket.WebSocketSession;

import java.time.Instant;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/** Type-safe dispatcher for the minimal E2A session, history, interrupt, and chat RPCs. */
public final class E2ARequestDispatcher {
    private static final Logger log = LoggerFactory.getLogger(E2ARequestDispatcher.class);
    private static final int HISTORY_PAGE_SIZE = 50;
    private static final long SHUTDOWN_AWAIT_SECONDS = 2;

    private final ObjectProvider<ServeOrchestrator> orchestratorProvider;
    private final ObjectProvider<AgentReadiness> readinessProvider;
    private final SessionStore sessionStore;
    private final BooleanSupplier modelConfigured;
    private final EvolutionWorkflowService evolutionService;
    private final SkillManager skillManager;
    private final TeamControlService teamControlService;
    private final TeamConversationService teamConversationService;
    private final TeamHistoryService teamHistoryService;
    private final ProjectDiffService projectDiffService;
    private final com.openjiuwen.swarm.server.runtime.plugin.PluginReloadService pluginReloadService;
    private DesignerRpcFacade designerRpcFacade;
    private DesignerChatService designerChatService;
    private final ExecutorService senderExecutor;
    private final Map<String, ActiveRequest> activeSessions = new ConcurrentHashMap<>();
    private final Map<String, ActiveTeamRequest> activeTeamSessions = new ConcurrentHashMap<>();
    private final Map<String, PendingInteraction> pendingInteractions = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> connectionSessions = new ConcurrentHashMap<>();
    private final Map<String, String> connectionForegroundSessions = new ConcurrentHashMap<>();

    /** Callback used to write one already-encoded E2A wire frame. */
    @FunctionalInterface
    public interface WireSender {
        void send(WebSocketSession session, Map<String, Object> wire) throws Exception;
    }

    public E2ARequestDispatcher(ObjectProvider<ServeOrchestrator> orchestratorProvider,
            ObjectProvider<AgentReadiness> readinessProvider, SessionStore sessionStore) {
        this(orchestratorProvider, readinessProvider, sessionStore,
                E2ARequestDispatcher::environmentModelConfigured, defaultEvolutionService(), defaultSenderExecutor(),
                null, null, null, null);
    }

    /** Legacy constructor used by callers that want to override the model-configured signal. */
    public E2ARequestDispatcher(ObjectProvider<ServeOrchestrator> orchestratorProvider,
            ObjectProvider<AgentReadiness> readinessProvider, SessionStore sessionStore,
            BooleanSupplier modelConfigured) {
        this(orchestratorProvider, readinessProvider, sessionStore, modelConfigured, defaultEvolutionService(),
                defaultSenderExecutor(), null, null, null, null);
    }

    /** Constructor allowing an embedded runtime to provide a bounded outbound sender executor. */
    public E2ARequestDispatcher(ObjectProvider<ServeOrchestrator> orchestratorProvider,
            ObjectProvider<AgentReadiness> readinessProvider, SessionStore sessionStore,
            BooleanSupplier modelConfigured, ExecutorService senderExecutor) {
        this(orchestratorProvider, readinessProvider, sessionStore, modelConfigured, defaultEvolutionService(),
                senderExecutor, null, null, null, null);
    }

    /** Constructor for an embedded Code flow with an explicit turn-diff store. */
    public E2ARequestDispatcher(ObjectProvider<ServeOrchestrator> orchestratorProvider,
            ObjectProvider<AgentReadiness> readinessProvider, SessionStore sessionStore,
            BooleanSupplier modelConfigured, ProjectDiffService projectDiffService) {
        this(orchestratorProvider, readinessProvider, sessionStore, modelConfigured, defaultEvolutionService(),
                defaultSenderExecutor(), null, null, null, null, projectDiffService);
    }

    /** Constructor allowing tests and embeddings to supply the Skill mutation transaction boundary. */
    public E2ARequestDispatcher(ObjectProvider<ServeOrchestrator> orchestratorProvider,
            ObjectProvider<AgentReadiness> readinessProvider, SessionStore sessionStore,
            BooleanSupplier modelConfigured, EvolutionWorkflowService evolutionService) {
        this(orchestratorProvider, readinessProvider, sessionStore, modelConfigured, evolutionService,
                defaultSenderExecutor(), null, null, null, null);
    }

    /** Complete constructor supplying both the evolution transaction boundary and outbound executor. */
    public E2ARequestDispatcher(ObjectProvider<ServeOrchestrator> orchestratorProvider,
            ObjectProvider<AgentReadiness> readinessProvider, SessionStore sessionStore,
            BooleanSupplier modelConfigured, EvolutionWorkflowService evolutionService,
            ExecutorService senderExecutor) {
        this(orchestratorProvider, readinessProvider, sessionStore, modelConfigured, evolutionService,
                senderExecutor, null, null, null, null);
    }

    /** Complete constructor including the process-owned skill control plane. */
    public E2ARequestDispatcher(ObjectProvider<ServeOrchestrator> orchestratorProvider,
            ObjectProvider<AgentReadiness> readinessProvider, SessionStore sessionStore,
            BooleanSupplier modelConfigured, EvolutionWorkflowService evolutionService,
            ExecutorService senderExecutor, SkillManager skillManager) {
        this(orchestratorProvider, readinessProvider, sessionStore, modelConfigured, evolutionService,
                senderExecutor, skillManager, null, null, null);
    }

    /** Complete constructor including the process-owned skill and team control planes. */
    public E2ARequestDispatcher(ObjectProvider<ServeOrchestrator> orchestratorProvider,
            ObjectProvider<AgentReadiness> readinessProvider, SessionStore sessionStore,
            BooleanSupplier modelConfigured, EvolutionWorkflowService evolutionService,
            ExecutorService senderExecutor, SkillManager skillManager, TeamControlService teamControlService) {
        this(orchestratorProvider, readinessProvider, sessionStore, modelConfigured, evolutionService,
                senderExecutor, skillManager, teamControlService, null, null);
    }

    /** Complete constructor including Team execution and recovery services. */
    public E2ARequestDispatcher(ObjectProvider<ServeOrchestrator> orchestratorProvider,
            ObjectProvider<AgentReadiness> readinessProvider, SessionStore sessionStore,
            BooleanSupplier modelConfigured, EvolutionWorkflowService evolutionService,
            ExecutorService senderExecutor, SkillManager skillManager, TeamControlService teamControlService,
            TeamConversationService teamConversationService, TeamHistoryService teamHistoryService) {
        this(orchestratorProvider, readinessProvider, sessionStore, modelConfigured, evolutionService,
                senderExecutor, skillManager, teamControlService, teamConversationService, teamHistoryService, null);
    }

    /** Complete constructor including persistent Code-turn diff capture. */
    public E2ARequestDispatcher(ObjectProvider<ServeOrchestrator> orchestratorProvider,
            ObjectProvider<AgentReadiness> readinessProvider, SessionStore sessionStore,
            BooleanSupplier modelConfigured, EvolutionWorkflowService evolutionService,
            ExecutorService senderExecutor, SkillManager skillManager, TeamControlService teamControlService,
            TeamConversationService teamConversationService, TeamHistoryService teamHistoryService,
            ProjectDiffService projectDiffService) {
        this(orchestratorProvider, readinessProvider, sessionStore, modelConfigured, evolutionService,
                senderExecutor, skillManager, teamControlService, teamConversationService, teamHistoryService,
                projectDiffService, null);
    }

    /** Complete constructor additionally wiring the plugin reload admin service. */
    public E2ARequestDispatcher(ObjectProvider<ServeOrchestrator> orchestratorProvider,
            ObjectProvider<AgentReadiness> readinessProvider, SessionStore sessionStore,
            BooleanSupplier modelConfigured, EvolutionWorkflowService evolutionService,
            ExecutorService senderExecutor, SkillManager skillManager, TeamControlService teamControlService,
            TeamConversationService teamConversationService, TeamHistoryService teamHistoryService,
            ProjectDiffService projectDiffService,
            com.openjiuwen.swarm.server.runtime.plugin.PluginReloadService pluginReloadService) {
        this.orchestratorProvider = orchestratorProvider;
        this.readinessProvider = readinessProvider;
        this.sessionStore = sessionStore;
        this.modelConfigured = modelConfigured;
        this.evolutionService = evolutionService;
        this.senderExecutor = senderExecutor;
        this.skillManager = skillManager;
        this.teamControlService = teamControlService;
        this.teamConversationService = teamConversationService;
        this.teamHistoryService = teamHistoryService;
        this.projectDiffService = projectDiffService;
        this.pluginReloadService = pluginReloadService;
    }

    private volatile com.openjiuwen.swarm.server.runtime.session.kvcache.KvCacheLifecycleBridge
            kvCacheLifecycleBridge;

    /**
     * Return the process KVC lifecycle bridge, activating the application
     * owner on first use. KVC OFF stays a cheap fail-open path.
     *
     * @return bridge, or {@code null} when KVC is disabled
     */
    private com.openjiuwen.swarm.server.runtime.session.kvcache.KvCacheLifecycleBridge kvCacheBridge() {
        com.openjiuwen.swarm.server.runtime.session.kvcache.KvCacheLifecycleBridge bridge = kvCacheLifecycleBridge;
        if (bridge != null) {
            // A cached bridge still follows live config changes (mirrors the
            // Python config-change set_enabled transition).
            bridge.refreshFromConfig();
            return bridge;
        }
        synchronized (this) {
            if (kvCacheLifecycleBridge == null) {
                try {
                    com.openjiuwen.swarm.server.runtime.session.kvcache.KvCacheApplicationOwner owner =
                            new com.openjiuwen.swarm.server.runtime.session.kvcache.KvCacheApplicationOwner();
                    owner.activateFromConfig();
                    if (owner.state() != com.openjiuwen.swarm.server.runtime.session.kvcache
                            .KvCacheApplicationOwner.State.ENABLED) {
                        return null;
                    }
                    kvCacheLifecycleBridge =
                            new com.openjiuwen.swarm.server.runtime.session.kvcache.KvCacheLifecycleBridge(owner);
                } catch (RuntimeException exception) {
                    return null;
                }
            }
            return kvCacheLifecycleBridge;
        }
    }

    private void kvCacheExecutionStarted(String sessionId, boolean isTeam, boolean hasHistory) {
        var bridge = kvCacheBridge();
        if (bridge != null) {
            bridge.executionStarted(sessionId, isTeam, hasHistory);
        }
    }

    private void kvCacheExecutionFinished(String sessionId, boolean succeeded) {
        var bridge = kvCacheBridge();
        if (bridge != null) {
            bridge.executionFinished(sessionId, succeeded);
        }
    }

    /**
     * Mirror Python {@code session_provisioner._dispatch_foreground_transition}:
     * when a session switch happens, the previously foregrounded session loses
     * visibility (an offload candidate) and the target session gains it.
     * Best-effort: KVC OFF stays a no-op, and a stale previous session id that
     * no longer exists is skipped instead of scheduling work for a dead session.
     */
    private void dispatchForegroundTransition(WebSocketSession socket, E2AEnvelope envelope,
            SessionMetadata target) {
        var bridge = kvCacheBridge();
        if (bridge == null) {
            log.debug("[KVC] foreground transition skipped (disabled): target={}", target.sessionId());
            return;
        }
        String targetSessionId = target.sessionId();
        String viewId = defaultText(params(envelope).get("view_id"), "default-view");
        String previousSessionId = connectionForegroundSessions.get(socket.getId());
        log.info("[KVC] foreground transition: previous={}, target={}",
                previousSessionId == null ? "<none>" : previousSessionId, targetSessionId);
        if (previousSessionId != null && !previousSessionId.equals(targetSessionId)) {
            Optional<SessionMetadata> previous = sessionStore.get(previousSessionId);
            if (previous.isPresent()) {
                bridge.foregroundChanged(previousSessionId, viewId, false,
                        "team".equals(previous.get().mode()), hasHistory(previousSessionId));
            }
        }
        connectionForegroundSessions.put(socket.getId(), targetSessionId);
        bridge.foregroundChanged(targetSessionId, viewId, true,
                "team".equals(target.mode()), hasHistory(targetSessionId));
    }

    private boolean hasHistory(String sessionId) {
        return !sessionStore.recentHistory(sessionId, HISTORY_PAGE_SIZE).isEmpty();
    }

    /**
     * Handle a typing-intent KVC prepare control request (the WebUI
     * {@code session.kvc.prepare} RPC). The reply always carries a stable
     * {@code outcome} so the client can reset its retry latch; KVC stays a
     * best-effort optimization that never fails the chat path.
     */
    private void kvcPrepare(WebSocketSession socket, E2AEnvelope envelope, WireSender sender) throws Exception {
        Map<String, Object> request = params(envelope);
        String sessionId = defaultText(request.get("session_id"), envelope.getSessionId());
        if (sessionId.isBlank()) {
            sendError(socket, envelope, sender, "BAD_REQUEST", "session_id is required");
            return;
        }
        Optional<SessionMetadata> metadata = authorizedSession(envelope, sessionId);
        if (metadata.isEmpty()) {
            sendError(socket, envelope, sender, "SESSION_NOT_FOUND", "Session not found: " + sessionId);
            return;
        }
        String intentId = defaultText(request.get("intent_id"), sessionId);
        com.openjiuwen.swarm.server.runtime.session.kvcache.KvCacheLifecycleBridge bridge = kvCacheBridge();
        String outcome;
        if (bridge == null) {
            outcome = "disabled";
        } else {
            try {
                outcome = bridge.sessionPreparing(sessionId, intentId,
                        "team".equals(metadata.get().mode()), hasHistory(sessionId));
            } catch (RuntimeException error) {
                // Best-effort control request: report the failure instead of
                // breaking the chat path.
                outcome = "failed";
            }
        }
        sendUnary(socket, envelope, sender, !"failed".equals(outcome), Map.of(
                "session_id", sessionId, "scheduled", "scheduled".equals(outcome), "outcome", outcome));
        log.info("[KVC] prepare intent: session_id={}, outcome={}", sessionId, outcome);
    }

    /**
     * Test seam: install a lifecycle bridge without activating the application
     * owner through configuration.
     *
     * @param bridge bridge to install, or {@code null} to restore lazy activation
     */
    void setKvCacheLifecycleBridge(
            com.openjiuwen.swarm.server.runtime.session.kvcache.KvCacheLifecycleBridge bridge) {
        this.kvCacheLifecycleBridge = bridge;
    }

    /**
     * Install the designer RPC facade when the designer module is present.
     *
     * @param facade designer facade, or {@code null} when unavailable
     */
    @Autowired(required = false)
    public void setDesignerRpcFacade(DesignerRpcFacade facade) {
        this.designerRpcFacade = facade;
    }

    /**
     * Install the designer leader chat service when the designer module is present.
     *
     * @param service designer chat service, or {@code null} when unavailable
     */
    @Autowired(required = false)
    public void setDesignerChatService(DesignerChatService service) {
        this.designerChatService = service;
    }

    private static EvolutionWorkflowService defaultEvolutionService() {
        return new EvolutionWorkflowService(new FileEvolutionWorkflowStore(
                Paths.getAgentWorkspaceDir().resolve("evolution")), EvolutionApplier.unavailable());
    }

    private static ExecutorService defaultSenderExecutor() {
        return com.openjiuwen.swarm.common.concurrent.Threads.newFixedDaemonExecutor(
                "e2a-sender-", E2AWireConfiguration.DEFAULT_DISPATCH_POOL_SIZE);
    }

    /** Dispatch one envelope. All supported and unsupported methods produce a wire response. */
    public void dispatch(WebSocketSession socket, E2AEnvelope envelope, WireSender sender) throws Exception {
        String method = text(envelope.getMethod());
        try {
            switch (method) {
                case "session.create" -> createSession(socket, envelope, sender);
                case "session.list" -> listSessions(socket, envelope, sender);
                case "session.get_metadata", "session.switch" -> getSession(socket, envelope, sender);
                case "session.rename" -> renameSession(socket, envelope, sender);
                case "session.pin" -> pinSession(socket, envelope, sender);
                case "session.delete" -> deleteSession(socket, envelope, sender);
                case "session.fork" -> forkSession(socket, envelope, sender);
                case "session.rewind" -> rewindSession(socket, envelope, sender);
                case "session.rebind_project" -> rebindProject(socket, envelope, sender);
                case "session.kvc.prepare" -> kvcPrepare(socket, envelope, sender);
                case "evolution.list", "evolution.approve", "evolution.reject",
                        "evolution.apply", "evolution.resume" -> evolution(socket, envelope, sender);
                case "skills.list", "skills.search", "skills.installed", "skills.get", "skills.toggle",
                        "skills.visibility.get", "skills.visibility.set", "skills.visibility.update",
                        "skills.install", "skills.install_builtin", "skills.import_local", "skills.uninstall",
                        "skills.reload" -> skills(socket, envelope, sender);
                case "team.templates.list", "team.bindings.list", "team.binding.create", "team.binding.generate",
                        "team.session.bind", "team.delete", "team.snapshot", "team.members.get",
                        "team.history.get", "team.mq.publish", "team.external_event",
                        "team.human.message" -> team(socket, envelope, sender);
                case "history.get" -> history(socket, envelope, sender);
                case "chat.interrupt" -> interrupt(socket, envelope, sender);
                case "chat.send" -> chat(socket, envelope, sender);
                case "plugins.reload", "plugins.install" -> plugins(socket, envelope, sender);
                case "designer.workspace.create", "designer.workspace.get",
                        "designer.workspace.session.create", "designer.workspace.session.compose",
                        "designer.graph.get", "designer.graph.list", "designer.graph.save",
                        "designer.graph.patch", "designer.media.capabilities",
                        "designer.run.start", "designer.run.get", "designer.run.pause",
                        "designer.run.cancel", "agent_templates.list", "agent_groups.show" ->
                        designer(socket, envelope, sender);
                default -> sendError(socket, envelope, sender, "METHOD_NOT_IMPLEMENTED",
                        "Method is not implemented: " + method);
            }
        } catch (UnsupportedOperationException error) {
            sendError(socket, envelope, sender, "MODE_NOT_IMPLEMENTED", error.getMessage());
        } catch (IllegalArgumentException error) {
            sendError(socket, envelope, sender, "BAD_REQUEST", error.getMessage());
        } catch (IllegalStateException error) {
            sendError(socket, envelope, sender, "CONFLICT", error.getMessage());
        }
    }

    private void plugins(WebSocketSession socket, E2AEnvelope envelope, WireSender sender) throws Exception {
        if (pluginReloadService == null) {
            sendError(socket, envelope, sender, "CAPABILITY_NOT_AVAILABLE",
                    "Plugin reload is not configured");
            return;
        }
        Map<String, Object> request = params(envelope);
        String jarFileName = text(request.get("jar_file_name"));
        String method = text(envelope.getMethod());
        Map<String, Object> payload;
        try {
            payload = "plugins.install".equals(method)
                    ? pluginReloadService.install(jarFileName)
                    : pluginReloadService.reload(jarFileName);
        } catch (IllegalArgumentException error) {
            sendError(socket, envelope, sender, "BAD_REQUEST", error.getMessage());
            return;
        }
        String status = String.valueOf(payload.get("status"));
        boolean success = "REPLACED".equals(status) || "INSTALLED".equals(status);
        sendUnary(socket, envelope, sender, success, payload);
    }

    private void designer(WebSocketSession socket, E2AEnvelope envelope, WireSender sender) throws Exception {
        if (designerRpcFacade == null) {
            sendError(socket, envelope, sender, "CAPABILITY_NOT_AVAILABLE",
                    "Designer RPC is not configured");
            return;
        }
        String method = text(envelope.getMethod());
        log.info("Designer RPC start: method={}, session={}", method, envelope.getSessionId());
        DesignerRpcResult result = designerRpcFacade.handle(method, params(envelope),
                new DesignerCallContext(text(envelope.getSessionId()), "",
                        defaultText(envelope.getChannel(), "web")));
        log.info("Designer RPC done: method={}, session={}, ok={}, code={}", method,
                envelope.getSessionId(), result.ok(), result.code());
        if (result.ok()) {
            sendUnary(socket, envelope, sender, true, result.payload());
            return;
        }
        sendError(socket, envelope, sender, result.code(), result.error());
    }

    private void designerChat(WebSocketSession socket, E2AEnvelope envelope, WireSender sender,
            String sessionId, SessionMetadata metadata) throws Exception {
        if (designerChatService == null) {
            sendError(socket, envelope, sender, "CAPABILITY_NOT_AVAILABLE",
                    "Designer chat is not configured");
            return;
        }
        String prompt = queryText(envelope);
        if (prompt.isBlank()) {
            sendError(socket, envelope, sender, "BAD_REQUEST", "query or content is required");
            return;
        }
        log.info("Designer chat start: session={}, promptChars={}, model={}", sessionId,
                prompt.length(), metadata.model());
        AtomicInteger sequence = new AtomicInteger();
        AtomicBoolean terminal = new AtomicBoolean();
        DesignerChatObserver observer = new DesignerChatObserver() {
            @Override
            public void onDelta(String text) {
                sendDesignerChunk(socket, envelope, sender, "chat.delta", text,
                        sequence.incrementAndGet(), false, terminal);
            }

            @Override
            public void onFinal(String text) {
                log.info("Designer chat final: session={}, chars={}", sessionId,
                        text == null ? 0 : text.length());
                sendDesignerChunk(socket, envelope, sender, "chat.final", text,
                        sequence.incrementAndGet(), true, terminal);
            }
        };
        try {
            designerChatService.chat(new DesignerChatRequest(sessionId, prompt, metadata.model(),
                    "", defaultText(envelope.getChannel(), "web")), observer);
        } catch (RuntimeException ex) {
            log.error("Designer chat failed: {}", ex.getMessage());
            sendDesignerChunk(socket, envelope, sender, "chat.final", "设计模式执行失败",
                    sequence.incrementAndGet(), true, terminal);
        }
    }

    private void sendDesignerChunk(WebSocketSession socket, E2AEnvelope envelope,
            WireSender sender, String eventType, String text, int sequence, boolean complete,
            AtomicBoolean terminal) {
        if (complete && !terminal.compareAndSet(false, true)) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", eventType);
        payload.put("content", text == null ? "" : text);
        log.info("Designer chat chunk: event={}, seq={}, complete={}, chars={}", eventType,
                sequence, complete, text == null ? 0 : text.length());
        try {
            // The gateway drops transport-terminal chunks before it dispatches
            // their payload. Deliver chat.final as a normal chunk; closing the
            // stream is the terminal signal, and this keeps the final content.
            sendChunk(socket, envelope, sender, payload, sequence, false);
        } catch (Exception ex) {
            log.warn("Failed to send designer chat chunk: {}", ex.getMessage());
        }
    }

    private void team(WebSocketSession socket, E2AEnvelope envelope, WireSender sender) throws Exception {
        if (teamControlService == null) {
            sendError(socket, envelope, sender, "CAPABILITY_NOT_AVAILABLE", "Team control plane is not configured");
            return;
        }
        String method = text(envelope.getMethod());
        Map<String, Object> request = params(envelope);
        try {
            Map<String, Object> payload = switch (method) {
                case "team.templates.list" -> teamControlService.templates();
                case "team.bindings.list" -> teamControlService.listBindings();
                case "team.binding.create" -> teamControlService.createBinding(
                        text(request.get("team_name")), text(request.get("template_id")));
                case "team.binding.generate" -> teamControlService.generateBinding(
                        defaultText(request.get("description"), text(request.get("prompt"))));
                case "team.session.bind" -> {
                    String sessionId = defaultText(request.get("session_id"), envelope.getSessionId());
                    if (authorizedSession(envelope, sessionId).isEmpty()) {
                        throw new TeamControlService.TeamControlException("SESSION_NOT_FOUND", "session not found");
                    }
                    yield teamControlService.bindSession(text(request.get("team_name")), sessionId);
                }
                case "team.delete" -> {
                    if (!"team".equals(defaultText(request.get("mode"), "team"))) {
                        throw new TeamControlService.TeamControlException(
                                "UNSUPPORTED_MODE", "team.delete is only supported for team mode");
                    }
                    yield teamControlService.delete(text(request.get("team_name")), text(envelope.getUserId()));
                }
                case "team.snapshot" -> {
                    SessionMetadata metadata = requiredTeamSession(envelope);
                    yield requireTeamHistory().snapshot(metadata.sessionId(), metadata.teamName());
                }
                case "team.members.get" -> {
                    SessionMetadata metadata = requiredTeamSession(envelope);
                    yield requireTeamHistory().members(metadata.sessionId(), metadata.teamName());
                }
                case "team.history.get" -> {
                    SessionMetadata metadata = requiredTeamSession(envelope);
                    yield requireTeamHistory().history(metadata.sessionId(), request.get("cursor"),
                            integer(request.get("limit"), 500), integer(request.get("max_bytes"), 1024 * 1024),
                            text(request.get("member_name")));
                }
                case "team.mq.publish", "team.external_event" -> {
                    SessionMetadata metadata = requiredTeamSession(envelope);
                    Map<String, Object> event = stringMap(request.get("payload"));
                    if (event.isEmpty()) {
                        event = stringMap(request.get("event"));
                    }
                    if (event.isEmpty()) {
                        event = new LinkedHashMap<>(request);
                    }
                    yield requireTeamHistory().publish(metadata.sessionId(), metadata.teamName(),
                            defaultText(envelope.getChannel(), "web"), envelope.getRequestId(), event);
                }
                case "team.human.message" -> {
                    SessionMetadata metadata = requiredTeamSession(envelope);
                    yield requireTeamHistory().humanMessage(metadata.sessionId(), metadata.teamName(),
                            defaultText(envelope.getChannel(), "web"), envelope.getRequestId(),
                            defaultText(request.get("sender"), envelope.getUserId()),
                            defaultText(request.get("target_member_id"), text(request.get("member_id"))),
                            defaultText(request.get("body"), text(request.get("content"))),
                            Boolean.TRUE.equals(request.get("broadcast")));
                }
                default -> throw new IllegalArgumentException("Unsupported team method");
            };
            sendUnary(socket, envelope, sender, true, payload);
        } catch (TeamControlService.TeamControlException error) {
            sendError(socket, envelope, sender, error.code(), error.getMessage());
        } catch (TeamConversationService.TeamConversationException error) {
            sendError(socket, envelope, sender, error.code(), error.getMessage());
        } catch (TeamBindingStore.TeamBindingStoreError error) {
            sendError(socket, envelope, sender, error.getCode(), error.getMessage());
        } catch (TeamEntityStore.TeamEntityStoreError error) {
            sendError(socket, envelope, sender, error.getCode(), error.getMessage());
        }
    }

    private void skills(WebSocketSession socket, E2AEnvelope envelope, WireSender sender) throws Exception {
        if (skillManager == null) {
            sendError(socket, envelope, sender, "CAPABILITY_NOT_AVAILABLE", "Skill manager is not configured");
            return;
        }
        Map<String, Object> request = params(envelope);
        String method = text(envelope.getMethod());
        if (Set.of("skills.install", "skills.install_builtin", "skills.import_local").contains(method)
                && !Boolean.TRUE.equals(request.get("approved"))) {
            sendError(socket, envelope, sender, "APPROVAL_REQUIRED",
                    "Skill installation requires explicit approval");
            return;
        }
        java.util.concurrent.CompletionStage<Map<String, Object>> result = switch (method) {
            case "skills.list" -> skillManager.handleSkillsList(request);
            case "skills.search" -> skillManager.handleSkillsSearch(request);
            case "skills.installed" -> skillManager.handleSkillsInstalled(request);
            case "skills.get" -> skillManager.handleSkillsGet(request);
            case "skills.toggle" -> skillManager.handleSkillsToggle(request);
            case "skills.visibility.get" -> skillManager.handleSkillsVisibilityGet(request);
            case "skills.visibility.set" -> skillManager.handleSkillsVisibilitySet(request);
            case "skills.visibility.update" -> skillManager.handleSkillsVisibilityUpdate(request);
            case "skills.install" -> skillManager.handleSkillsInstall(request);
            case "skills.install_builtin" -> skillManager.handleSkillsInstallBuiltin(request);
            case "skills.import_local" -> skillManager.handleSkillsImportLocal(request);
            case "skills.uninstall" -> skillManager.handleSkillsUninstall(request);
            case "skills.reload" -> skillManager.handleSkillsReload(request);
            default -> throw new IllegalArgumentException("Unsupported skill method");
        };
        java.util.concurrent.Executor responseExecutor = senderExecutor == null ? Runnable::run : senderExecutor;
        result.whenCompleteAsync((payload, error) -> {
            try {
                if (error == null) {
                    sendUnary(socket, envelope, sender, true, payload);
                    return;
                }
                Throwable cause = unwrap(error);
                if (cause instanceof SkillCatalog.SkillCatalogException catalogError) {
                    sendError(socket, envelope, sender, catalogError.code(), catalogError.getMessage());
                } else if (cause instanceof SkillManager.SkillCapabilityUnavailableException unavailable) {
                    sendError(socket, envelope, sender, "CAPABILITY_NOT_AVAILABLE", unavailable.getMessage());
                } else if (cause instanceof IllegalArgumentException) {
                    sendError(socket, envelope, sender, "BAD_REQUEST", cause.getMessage());
                } else {
                    log.error("Skill RPC failed, method={}", envelope.getMethod(), cause);
                    sendError(socket, envelope, sender, "SKILL_OPERATION_FAILED", "Skill operation failed");
                }
            } catch (Exception sendError) {
                log.warn("Unable to send skill RPC response, method={}, error={}",
                        envelope.getMethod(), sendError.getMessage());
            }
        }, responseExecutor);
    }

    private static Throwable unwrap(Throwable error) {
        Throwable current = error;
        while ((current instanceof java.util.concurrent.CompletionException
                || current instanceof java.util.concurrent.ExecutionException) && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    /** @return whether an extension chat hook should be invoked for this method. */
    public static boolean isChatMethod(String method) {
        return "chat.send".equals(method);
    }

    /** Cancel all streams owned by a disconnected WebSocket. */
    public void disconnect(String connectionId) {
        connectionForegroundSessions.remove(connectionId);
        Set<String> sessions = connectionSessions.remove(connectionId);
        if (sessions == null) {
            return;
        }
        for (String sessionId : sessions) {
            ActiveTeamRequest team = activeTeamSessions.get(sessionId);
            if (team != null && connectionId.equals(team.socket().getId())) {
                team.cancelled().set(true);
                if (teamConversationService != null) {
                    teamConversationService.cancel(sessionId);
                }
                finishTeamActive(team, true, null, "TEAM_DISCONNECTED");
            }
            ActiveRequest active = activeSessions.get(sessionId);
            if (active != null && connectionId.equals(active.socket().getId())) {
                active.cancelled().set(true);
                cancelRuntime(sessionId);
                finishActive(active, true, null);
            }
        }
    }

    /** Cancel and release all in-flight state during server shutdown. */
    public void shutdown() {
        for (ActiveTeamRequest active : activeTeamSessions.values()) {
            active.cancelled().set(true);
            if (teamConversationService != null) {
                teamConversationService.cancel(active.sessionId());
            }
            finishTeamActive(active, true, null, "TEAM_SHUTDOWN");
        }
        activeTeamSessions.clear();
        for (Map.Entry<String, ActiveRequest> entry : activeSessions.entrySet()) {
            entry.getValue().cancelled().set(true);
            cancelRuntime(entry.getKey());
            finishActive(entry.getValue(), true, null);
        }
        activeSessions.clear();
        pendingInteractions.clear();
        connectionSessions.clear();
        connectionForegroundSessions.clear();
        RuntimePromptContextRegistry.clear();
        if (senderExecutor != null) {
            senderExecutor.shutdown();
            try {
                if (!senderExecutor.awaitTermination(SHUTDOWN_AWAIT_SECONDS, TimeUnit.SECONDS)) {
                    senderExecutor.shutdownNow();
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                senderExecutor.shutdownNow();
            }
        }
    }

    private void createSession(WebSocketSession socket, E2AEnvelope envelope, WireSender sender) throws Exception {
        Map<String, Object> params = params(envelope);
        String mode = defaultText(params.get("mode"), "agent");
        String workMode = defaultText(params.get("work_mode"), "work");
        if (!Set.of("agent", "team", "designer").contains(mode)
                || !Set.of("work", "code", "design").contains(workMode)) {
            sendError(socket, envelope, sender, "MODE_NOT_IMPLEMENTED",
                    "Only agent/team/designer work/code/design sessions are implemented");
            return;
        }
        try {
            String requestedModel = defaultText(params.get("model_name"), text(params.get("model")));
            Optional<ModelProfile> selected = ModelConfiguration.resolve(requestedModel);
            if (!requestedModel.isBlank() && selected.isEmpty()) {
                sendError(socket, envelope, sender, "MODEL_NOT_CONFIGURED", "Requested model is not configured");
                return;
            }
            SessionCreateRequest request = new SessionCreateRequest(
                    text(params.get("create_token")), defaultText(envelope.getChannel(), "web"),
                    defaultText(envelope.getUserId(), text(params.get("user_id"))), text(params.get("title")),
                    mode, workMode, selected.map(ModelProfile::modelName)
                            .orElseGet(E2ARequestDispatcher::modelName),
                    defaultText(params.get("project_id"), "default"),
                    text(params.get("project_dir")));
            SessionCreateResult created = sessionStore.create(request);
            Map<String, Object> payload = new LinkedHashMap<>(created.metadata().toMap());
            payload.put("created", created.created());
            sendUnary(socket, envelope, sender, true, payload);
        } catch (UnsupportedOperationException error) {
            sendError(socket, envelope, sender, "MODE_NOT_IMPLEMENTED", error.getMessage());
        } catch (IllegalArgumentException error) {
            sendError(socket, envelope, sender, "BAD_REQUEST", error.getMessage());
        }
    }

    private void listSessions(WebSocketSession socket, E2AEnvelope envelope, WireSender sender) throws Exception {
        int limit = Math.max(1, Math.min(integer(params(envelope).get("limit"), 20), 200));
        int offset = Math.max(0, integer(params(envelope).get("offset"), 0));
        String requester = text(envelope.getUserId());
        List<SessionMetadata> allowed = sessionStore.listAll().stream()
                .filter(metadata -> requester.isEmpty() || metadata.userId().isEmpty()
                        || requester.equals(metadata.userId()))
                .toList();
        int from = Math.min(offset, allowed.size());
        int to = Math.min(from + limit, allowed.size());
        List<Map<String, Object>> sessions = allowed.subList(from, to).stream()
                .map(SessionMetadata::toMap).toList();
        sendUnary(socket, envelope, sender, true,
                Map.of("sessions", sessions, "total", allowed.size(), "limit", limit, "offset", offset));
    }

    private void getSession(WebSocketSession socket, E2AEnvelope envelope, WireSender sender) throws Exception {
        Optional<SessionMetadata> metadata = authorizedSession(envelope);
        if (metadata.isEmpty()) {
            sendError(socket, envelope, sender, "SESSION_NOT_FOUND", "Session not found");
            return;
        }
        if ("session.switch".equals(text(envelope.getMethod()))) {
            dispatchForegroundTransition(socket, envelope, metadata.get());
        }
        sendUnary(socket, envelope, sender, true, metadata.get().toMap());
    }

    private void renameSession(WebSocketSession socket, E2AEnvelope envelope, WireSender sender) throws Exception {
        Optional<SessionMetadata> metadata = authorizedSession(envelope);
        if (metadata.isEmpty()) {
            sendError(socket, envelope, sender, "SESSION_NOT_FOUND", "Session not found");
            return;
        }
        String sessionId = metadata.get().sessionId();
        if (!params(envelope).containsKey("title")) {
            sendUnary(socket, envelope, sender, true,
                    Map.of("session_id", sessionId, "title", metadata.get().title()));
            return;
        }
        SessionMetadata updated = sessionStore.rename(sessionId, text(params(envelope).get("title"))).orElseThrow();
        sendUnary(socket, envelope, sender, true,
                Map.of("session_id", sessionId, "title", updated.title()));
    }

    private void pinSession(WebSocketSession socket, E2AEnvelope envelope, WireSender sender) throws Exception {
        Optional<SessionMetadata> metadata = authorizedSession(envelope);
        if (metadata.isEmpty()) {
            sendError(socket, envelope, sender, "SESSION_NOT_FOUND", "Session not found");
            return;
        }
        Object pinnedValue = params(envelope).get("pinned");
        if (!(pinnedValue instanceof Boolean pinned)) {
            sendError(socket, envelope, sender, "BAD_REQUEST", "pinned must be boolean");
            return;
        }
        SessionMetadata updated = sessionStore.pin(metadata.get().sessionId(), pinned).orElseThrow();
        sendUnary(socket, envelope, sender, true,
                Map.of("pinned", updated.pinned(), "pin_order", updated.pinOrder()));
    }

    private void deleteSession(WebSocketSession socket, E2AEnvelope envelope, WireSender sender) throws Exception {
        Optional<SessionMetadata> metadata = authorizedSession(envelope);
        if (metadata.isEmpty()) {
            sendError(socket, envelope, sender, "SESSION_NOT_FOUND", "Session not found");
            return;
        }
        String sessionId = metadata.get().sessionId();
        boolean isTeam = activeTeamSessions.containsKey(sessionId)
                || "team".equals(metadata.get().mode());
        var bridge = kvCacheBridge();
        ActiveRequest active = activeSessions.get(sessionId);
        ActiveTeamRequest teamActive = activeTeamSessions.get(sessionId);
        boolean destructiveStarted = false;
        if (bridge != null) {
            // Tombstone first so a late activity event cannot repopulate the
            // cache of a dying session; then run the bounded terminal evict.
            bridge.sessionDeleting(sessionId, isTeam).join();
        }
        if (active != null) {
            active.cancelled().set(true);
            cancelRuntime(sessionId);
            finishActive(active, true, null);
            destructiveStarted = true;
        }
        if (teamActive != null) {
            teamActive.cancelled().set(true);
            if (teamConversationService != null) {
                teamConversationService.cancel(sessionId);
            }
            finishTeamActive(teamActive, true, null, "TEAM_CANCELLED");
            destructiveStarted = true;
        }
        pendingInteractions.remove(sessionId);
        if (!sessionStore.delete(sessionId)) {
            if (bridge != null && !destructiveStarted) {
                bridge.deleteFailed(sessionId, false);
            }
            sendError(socket, envelope, sender, "SESSION_NOT_FOUND", "Session not found");
            return;
        }
        if (bridge != null) {
            bridge.deleteCommitted(sessionId);
        }
        sendUnary(socket, envelope, sender, true, Map.of("session_id", sessionId));
    }

    private void forkSession(WebSocketSession socket, E2AEnvelope envelope, WireSender sender) throws Exception {
        Optional<SessionMetadata> source = authorizedSession(envelope);
        if (source.isEmpty()) {
            sendError(socket, envelope, sender, "SESSION_NOT_FOUND", "Session not found");
            return;
        }
        Map<String, Object> values = params(envelope);
        String token = text(values.get("create_token"));
        if (token.isEmpty()) {
            sendError(socket, envelope, sender, "BAD_REQUEST", "create_token is required");
            return;
        }
        SessionMetadata original = source.get();
        SessionCreateRequest request = new SessionCreateRequest(token, original.channelId(), original.userId(),
                original.title(), original.mode(), original.workMode(), original.model(), original.projectId(),
                original.projectDir());
        SessionCreateResult result = sessionStore.fork(original.sessionId(), text(values.get("through_record_id")),
                request);
        Map<String, Object> payload = new LinkedHashMap<>(result.metadata().toMap());
        payload.put("created", result.created());
        payload.put("source_session_id", original.sessionId());
        sendUnary(socket, envelope, sender, true, payload);
    }

    private void rewindSession(WebSocketSession socket, E2AEnvelope envelope, WireSender sender) throws Exception {
        Optional<SessionMetadata> metadata = authorizedSession(envelope);
        if (metadata.isEmpty()) {
            sendError(socket, envelope, sender, "SESSION_NOT_FOUND", "Session not found");
            return;
        }
        int turns = integer(params(envelope).get("turns"), 1);
        String sessionId = metadata.get().sessionId();
        if (activeSessions.containsKey(sessionId)) {
            sendError(socket, envelope, sender, "SESSION_BUSY", "Session has an active chat stream");
            return;
        }
        int remaining = sessionStore.rewind(sessionId, turns);
        ServeOrchestrator orchestrator = orchestratorProvider.getIfAvailable();
        if (orchestrator != null) {
            orchestrator.resetConversation(sessionId);
        }
        sendUnary(socket, envelope, sender, true,
                Map.of("session_id", sessionId, "remaining_records", remaining, "rewound_turns", turns));
    }

    private void rebindProject(WebSocketSession socket, E2AEnvelope envelope, WireSender sender) throws Exception {
        Optional<SessionMetadata> metadata = authorizedSession(envelope);
        if (metadata.isEmpty()) {
            sendError(socket, envelope, sender, "SESSION_NOT_FOUND", "Session not found");
            return;
        }
        Map<String, Object> values = params(envelope);
        Optional<SessionMetadata> updated = sessionStore.bindProject(metadata.get().sessionId(),
                defaultText(values.get("project_id"), "default"), text(values.get("project_dir")),
                defaultText(values.get("work_mode"), "work"));
        sendUnary(socket, envelope, sender, true, updated.orElseThrow().toMap());
    }

    private void evolution(WebSocketSession socket, E2AEnvelope envelope, WireSender sender) throws Exception {
        Optional<SessionMetadata> metadata = authorizedSession(envelope);
        if (metadata.isEmpty()) {
            sendError(socket, envelope, sender, "SESSION_NOT_FOUND", "Session not found");
            return;
        }
        String sessionId = metadata.get().sessionId();
        String workflowId = text(params(envelope).get("workflow_id"));
        try {
            Object result = switch (text(envelope.getMethod())) {
                case "evolution.list" -> evolutionService.list(sessionId).stream()
                        .map(com.openjiuwen.swarm.server.runtime.evolution.EvolutionWorkflow::toPublicMap).toList();
                case "evolution.approve" -> evolutionService.approve(sessionId, workflowId).toPublicMap();
                case "evolution.reject" -> evolutionService.reject(sessionId, workflowId,
                        text(params(envelope).get("reason"))).toPublicMap();
                case "evolution.apply" -> evolutionService.apply(sessionId, workflowId).toPublicMap();
                case "evolution.resume" -> evolutionService.resume(sessionId, workflowId).toPublicMap();
                default -> throw new IllegalArgumentException("Unsupported evolution method");
            };
            sendUnary(socket, envelope, sender, true, Map.of("session_id", sessionId, "result", result));
        } catch (com.openjiuwen.swarm.server.runtime.evolution.EvolutionWorkflowException error) {
            sendError(socket, envelope, sender, error.code(), error.getMessage());
        }
    }

    private void history(WebSocketSession socket, E2AEnvelope envelope, WireSender sender) throws Exception {
        String sessionId = requiredSessionId(envelope);
        if (sessionId == null) {
            sendError(socket, envelope, sender, "BAD_REQUEST", "session_id is required");
            return;
        }
        try {
            if (authorizedSession(envelope).isEmpty()) {
                sendError(socket, envelope, sender, "SESSION_NOT_FOUND", "Session not found");
                return;
            }
            int pageIndex = integer(params(envelope).get("page_idx"), 1);
            if (params(envelope).containsKey("cursor")) {
                HistoryCursorPage cursorPage = HistoryCursorPage.select(sessionId, sessionStore.listHistory(sessionId),
                        params(envelope).get("cursor"), integer(params(envelope).get("limit"), HISTORY_PAGE_SIZE));
                AtomicInteger sequence = new AtomicInteger();
                for (HistoryRecord record : cursorPage.records()) {
                    Map<String, Object> payload = new LinkedHashMap<>(cursorPage.metadata());
                    payload.put("event_type", "history.message");
                    payload.put("session_id", sessionId);
                    payload.put("message", record.toMap());
                    sendChunk(socket, envelope, sender, payload, sequence.incrementAndGet(), false);
                }
                Map<String, Object> done = new LinkedHashMap<>(cursorPage.metadata());
                done.put("event_type", "history.message");
                done.put("session_id", sessionId);
                done.put("status", "done");
                sendChunk(socket, envelope, sender, done, sequence.incrementAndGet(), true);
                return;
            }
            HistoryPage page = sessionStore.historyPage(sessionId, pageIndex, HISTORY_PAGE_SIZE);
            AtomicInteger sequence = new AtomicInteger();
            for (HistoryRecord record : page.records()) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("event_type", "history.message");
                payload.put("message", record.toMap());
                payload.put("session_id", sessionId);
                payload.put("page_idx", page.pageIndex());
                payload.put("total_pages", page.totalPages());
                sendChunk(socket, envelope, sender, payload, sequence.incrementAndGet(), false);
            }
            Map<String, Object> done = new LinkedHashMap<>();
            done.put("event_type", "history.message");
            done.put("status", "done");
            done.put("session_id", sessionId);
            done.put("page_idx", page.pageIndex());
            done.put("total_pages", page.totalPages());
            sendChunk(socket, envelope, sender, done, sequence.incrementAndGet(), true);
        } catch (IllegalArgumentException error) {
            sendError(socket, envelope, sender, "NOT_FOUND", error.getMessage());
        }
    }

    private void interrupt(WebSocketSession socket, E2AEnvelope envelope, WireSender sender) throws Exception {
        String sessionId = requiredSessionId(envelope);
        if (sessionId == null) {
            sendError(socket, envelope, sender, "BAD_REQUEST", "session_id is required");
            return;
        }
        if (authorizedSession(envelope).isEmpty()) {
            sendError(socket, envelope, sender, "SESSION_NOT_FOUND", "Session not found");
            return;
        }
        ActiveRequest active = activeSessions.get(sessionId);
        ActiveTeamRequest teamActive = activeTeamSessions.get(sessionId);
        if (active != null) {
            active.cancelled().set(true);
        }
        cancelRuntime(sessionId);
        if (teamActive != null) {
            teamActive.cancelled().set(true);
            if (teamConversationService != null) {
                teamConversationService.cancel(sessionId);
            }
            finishTeamActive(teamActive, true, null, "TEAM_CANCELLED");
        }
        PendingInteraction abandoned = pendingInteractions.remove(sessionId);
        if (active != null) {
            finishActive(active, true, null);
        } else if (abandoned != null) {
            completeCodeTurn(abandoned.codeTurn(), abandoned.requestId(), true, null);
        }
        sendUnary(socket, envelope, sender, true, Map.of(
                "accepted", true, "session_id", sessionId,
                "cancelled", active != null || teamActive != null));
    }

    private void chat(WebSocketSession socket, E2AEnvelope envelope, WireSender sender) throws Exception {
        String sessionId = requiredSessionId(envelope);
        if (sessionId == null) {
            sendError(socket, envelope, sender, "BAD_REQUEST", "session_id is required");
            return;
        }
        Optional<SessionMetadata> metadata = authorizedSession(envelope);
        if (metadata.isEmpty()) {
            sendError(socket, envelope, sender, "SESSION_NOT_FOUND", "Session not found: " + sessionId);
            return;
        }
        String requestedMode = defaultText(params(envelope).get("mode"), metadata.get().mode());
        String requestedWorkMode = defaultText(params(envelope).get("work_mode"), metadata.get().workMode());
        if ("team.design".equals(requestedMode)) {
            designerChat(socket, envelope, sender, sessionId, metadata.get());
            return;
        }
        if ("team".equals(metadata.get().mode()) && isInteractionResume(envelope)) {
            ActiveTeamRequest active = activeTeamSessions.get(sessionId);
            if (active == null || !active.socket().getId().equals(socket.getId())
                    || teamConversationService == null
                    || !teamConversationService.submitApproval(sessionId, params(envelope).get("answers"))) {
                sendError(socket, envelope, sender, "APPROVAL_NOT_FOUND",
                        "The permission card is stale, invalid, or belongs to another session");
                return;
            }
            Map<String, Object> accepted = new LinkedHashMap<>();
            accepted.put("event_type", "runtime.accepted");
            accepted.put("accepted", true);
            enrich(accepted, sessionId, envelope.getRequestId(), 1);
            sendChunk(socket, envelope, sender, accepted, 1, true);
            return;
        }
        if ("team".equals(requestedMode)) {
            if (!Set.of("work", "code").contains(requestedWorkMode)) {
                sendError(socket, envelope, sender, "MODE_NOT_IMPLEMENTED",
                        "Team chat requires work or code mode");
                return;
            }
            if (teamControlService == null) {
                sendError(socket, envelope, sender, "CAPABILITY_NOT_AVAILABLE",
                        "Team control plane is not configured");
                return;
            }
            ModelSelection selection = selectModel(socket, envelope, sender, metadata.get());
            if (selection == null) {
                return;
            }
            metadata = Optional.of(selection.metadata());
            String prompt = queryText(envelope);
            if (prompt.isBlank()) {
                sendError(socket, envelope, sender, "BAD_REQUEST", "query or content is required");
                return;
            }
            SessionMetadata teamMetadata;
            try {
                teamMetadata = teamControlService.ensureAutoTeamBinding(sessionId, prompt);
            } catch (TeamControlService.TeamControlException error) {
                sendError(socket, envelope, sender, error.code(), error.getMessage());
                return;
            } catch (TeamBindingStore.TeamBindingStoreError error) {
                sendError(socket, envelope, sender, error.getCode(), error.getMessage());
                return;
            } catch (TeamEntityStore.TeamEntityStoreError error) {
                sendError(socket, envelope, sender, error.getCode(), error.getMessage());
                return;
            }
            Map<String, Object> teamParams = new LinkedHashMap<>(params(envelope));
            teamParams.put("team_name", teamMetadata.teamName());
            if (!teamMetadata.teamTemplateId().isBlank()) {
                teamParams.put("team_template_id", teamMetadata.teamTemplateId());
            }
            envelope.setParams(teamParams);
            RuntimePromptContextRegistry.put(runtimePromptContext(teamMetadata, envelope));
            teamChat(socket, envelope, sender, teamMetadata);
            return;
        }
        if ("team".equals(metadata.get().mode())) {
            sendError(socket, envelope, sender, "MODE_NOT_IMPLEMENTED",
                    "A team session cannot be used in agent mode");
            return;
        }
        if (!"agent".equals(metadata.get().mode())
                || !com.openjiuwen.swarm.common.WorkMode.SUPPORTED_WORK_MODES.contains(metadata.get().workMode())) {
            sendError(socket, envelope, sender, "MODE_NOT_IMPLEMENTED",
                    "Agent chat requires work or code work_mode");
            return;
        }
        if (!"agent".equals(requestedMode)
                || !com.openjiuwen.swarm.common.WorkMode.SUPPORTED_WORK_MODES.contains(requestedWorkMode)) {
            sendError(socket, envelope, sender, "MODE_NOT_IMPLEMENTED",
                    "Agent chat requires work or code work_mode");
            return;
        }
        UserTurnRec userTurn = userTurn(metadata.get(), envelope, queryText(envelope));
        if (userTurn.commandIntent().type()
                != com.openjiuwen.swarm.server.runtime.agent_adapter.SlashCommandParsers.CommandType.NONE) {
            if (activeSessions.containsKey(sessionId)) {
                sendError(socket, envelope, sender, "SESSION_BUSY", "Session has an active chat stream");
                return;
            }
            SlashCommandService commands = new SlashCommandService(sessionStore,
                    orchestratorProvider.getIfAvailable(), SlashCommandService.ContextCompactor.unavailable(),
                    evolutionService, (request, intent) -> AuthorizationDecision.allow());
            var commandResult = commands.execute(new CommandRequest(userTurn,
                    defaultText(envelope.getUserId(), metadata.get().userId()), envelope.getRequestId()));
            if (commandResult.handled()) {
                if (!commandResult.success()) {
                    sendError(socket, envelope, sender, commandResult.code(), commandResult.message());
                } else {
                    Map<String, Object> payload = new LinkedHashMap<>(commandResult.payload());
                    payload.put("event_type", "chat.final");
                    payload.put("is_complete", true);
                    payload.putIfAbsent("content", defaultText(payload.get("output"), "Command completed"));
                    sendChunk(socket, envelope, sender, payload, 1, true);
                }
                return;
            }
        }
        ModelSelection selection = selectModel(socket, envelope, sender, metadata.get());
        if (selection == null) {
            return;
        }
        ModelProfile profile = selection.profile();
        metadata = Optional.of(selection.metadata());
        AgentReadiness readiness = readinessProvider.getIfAvailable();
        ServeOrchestrator orchestrator = orchestratorProvider.getIfAvailable();
        if (!modelConfigured.getAsBoolean() || orchestrator == null
                || (readiness != null && !readiness.isAgentLoaded())) {
            sendError(socket, envelope, sender, "MODEL_NOT_CONFIGURED",
                    "Agent model is not configured or is still initializing");
            return;
        }

        String userText = queryText(envelope);
        PendingInteraction pending = pendingInteractions.get(sessionId);
        boolean resumeInteraction = pending != null && isInteractionResume(envelope);
        if (pending != null && !resumeInteraction) {
            sendError(socket, envelope, sender, "APPROVAL_PENDING",
                    "Answer or cancel the pending tool approval before starting another request");
            return;
        }
        if (userText.isBlank() && !resumeInteraction && !requestCarriesAttachments(envelope)) {
            sendError(socket, envelope, sender, "BAD_REQUEST", "query or content is required");
            return;
        }
        ContextWindowResolver.ResolvedContext context = ContextWindowResolver.resolve(profile.modelName());
        QueryChunkEventMapper mapper = new QueryChunkEventMapper(context.contextMax(), context.model(), sessionId);
        AtomicInteger sequence = new AtomicInteger();
        AtomicBoolean terminal = new AtomicBoolean();
        ProjectDiffService.TurnCapture codeTurn = resumeInteraction
                ? pending.codeTurn() : beginCodeTurn(metadata.get(), envelope, userText);
        ActiveRequest active = new ActiveRequest(sessionId, envelope, socket, sender,
                new AtomicBoolean(), terminal, mapper, sequence, resumeInteraction, codeTurn,
                new OrderedStreamSender(senderExecutor));
        if (activeSessions.putIfAbsent(sessionId, active) != null) {
            sendError(socket, envelope, sender, "SESSION_BUSY", "Session already has an active chat stream");
            return;
        }
        connectionSessions.computeIfAbsent(socket.getId(), ignored -> ConcurrentHashMap.newKeySet()).add(sessionId);

        double startedAt = now();
        try {
            List<HistoryRecord> previous = resumeInteraction
                    ? List.of() : sessionStore.recentHistory(sessionId, HISTORY_PAGE_SIZE);
            List<Map<String, Object>> imageFiles = resumeInteraction
                    ? List.of() : UserPromptBuilder.extractMultimodalImageFiles(params(envelope));
            if (!resumeInteraction) {
                sessionStore.appendHistory(sessionId, HistoryRecord.user(envelope.getRequestId(),
                        defaultText(envelope.getChannel(), "web"), userText, startedAt,
                        historyMediaPayload(imageFiles)));
            }
            sessionStore.markProcessing(sessionId, true);
            kvCacheExecutionStarted(sessionId, "team".equals(metadata.get().mode()),
                    !previous.isEmpty());
            ServeRequest request = E2AServeBridge.toServeRequest(envelope);
            request.setConversationId(sessionId);
            request.setStream(true);
            applySessionWorkspace(request, metadata.get());
            Object renderedTurn = UserTurn.render(userTurn.withText(userText));
            request.setMessages(resumeInteraction ? List.of() : conversationMessages(previous, renderedTurn));
            attachMultimodalImageMetadata(request, imageFiles);
            mapper.setEstimatedTokens(estimateRequestTokens(request));
            if (resumeInteraction) {
                Map<String, Object> requestMetadata = request.getMetadata() == null
                        ? new LinkedHashMap<>() : new LinkedHashMap<>(request.getMetadata());
                requestMetadata.put("runtime.remoteToolResults",
                        approvalResults(pending, params(envelope).get("answers")));
                request.setMetadata(requestMetadata);
            }
            RuntimePromptContextRegistry.put(runtimePromptContext(metadata.get(), envelope));
            QueryStreamObserver observer = new QueryStreamObserver() {
                @Override
                public synchronized void onNext(QueryChunk chunk) {
                    if (terminal.get() || active.cancelled().get() || !socket.isOpen()) {
                        return;
                    }
                    try {
                        if (chunk.getData() instanceof Map<?, ?> data
                                && "permission.awaiting".equals(data.get("type"))
                                && isInteractiveInterrupt(data)) {
                            pauseForInteraction(active, data);
                        } else if (QueryChunk.TYPE_INTERRUPT.equals(chunk.getType())) {
                            if (isInteractiveInterrupt(chunk.getData())) {
                                pauseForInteraction(active, chunk.getData());
                            } else {
                                finishActive(active, true, null);
                            }
                        } else if (QueryChunk.TYPE_ERROR.equals(chunk.getType())) {
                            finishActive(active, false, extractError(chunk.getData()));
                        } else {
                            mapper.visibleEvents(chunk).forEach(payload -> sendActive(active, payload, false));
                        }
                    } catch (RuntimeException error) {
                        finishActive(active, false, error.getMessage());
                    }
                }

                @Override
                public void onError(Throwable error) {
                    finishActive(active, false, error == null ? "Agent stream failed" : error.getMessage());
                }

                @Override
                public void onComplete() {
                    finishActive(active, active.cancelled().get(), null);
                }

                @Override
                public boolean isCancelled() {
                    return terminal.get() || active.cancelled().get() || !socket.isOpen();
                }

            };
            if (resumeInteraction) {
                com.openjiuwen.swarm.agents.harness.common.rails.ResumedToolEvents.bind(sessionId, active,
                        event -> observer.onNext(new QueryChunk(QueryChunk.TYPE_CHUNK, event)));
            }
            orchestrator.streamQuery(request, observer);
        } catch (RuntimeException error) {
            finishActive(active, false, error.getMessage(), "AGENT_EXECUTION_ERROR");
        }
    }

    private ModelSelection selectModel(WebSocketSession socket, E2AEnvelope envelope, WireSender sender,
            SessionMetadata metadata) throws Exception {
        String requestedModel = defaultText(params(envelope).get("model_name"), metadata.model());
        Optional<ModelProfile> selectedProfile = ModelConfiguration.resolve(requestedModel);
        if (selectedProfile.isEmpty()) {
            sendError(socket, envelope, sender, "MODEL_NOT_CONFIGURED",
                    requestedModel.isBlank() ? "Agent model is not configured"
                            : "Requested model is not configured");
            return null;
        }
        ModelProfile profile = selectedProfile.get();
        SessionMetadata selectedMetadata = metadata;
        if (!profile.modelName().equals(metadata.model())) {
            Optional<SessionMetadata> updated = sessionStore.bindModel(metadata.sessionId(), profile.modelName());
            if (updated.isEmpty()) {
                sendError(socket, envelope, sender, "SESSION_NOT_FOUND",
                        "Session not found: " + metadata.sessionId());
                return null;
            }
            selectedMetadata = updated.get();
        }
        Map<String, Object> modelParams = new LinkedHashMap<>(params(envelope));
        modelParams.put("model_name", profile.modelName());
        modelParams.put("model_revision", ModelConfiguration.revision(profile));
        envelope.setParams(modelParams);
        return new ModelSelection(profile, selectedMetadata);
    }

    private void teamChat(WebSocketSession socket, E2AEnvelope envelope, WireSender sender,
            SessionMetadata metadata) throws Exception {
        if (teamConversationService == null) {
            sendError(socket, envelope, sender, "CAPABILITY_NOT_AVAILABLE",
                    "Team conversation runtime is not configured");
            return;
        }
        String prompt = queryText(envelope);
        if (prompt.isBlank()) {
            sendError(socket, envelope, sender, "BAD_REQUEST", "query or content is required");
            return;
        }
        ActiveTeamRequest active = new ActiveTeamRequest(metadata.sessionId(), metadata.teamName(), envelope,
                socket, sender,
                new AtomicBoolean(), new AtomicBoolean(), new AtomicInteger(), new StringBuilder());
        if (activeTeamSessions.putIfAbsent(metadata.sessionId(), active) != null
                || activeSessions.containsKey(metadata.sessionId())) {
            activeTeamSessions.remove(metadata.sessionId(), active);
            sendError(socket, envelope, sender, "SESSION_BUSY", "Session already has an active chat stream");
            return;
        }
        connectionSessions.computeIfAbsent(socket.getId(), ignored -> ConcurrentHashMap.newKeySet())
                .add(metadata.sessionId());
        try {
            sessionStore.appendHistory(metadata.sessionId(), HistoryRecord.user(envelope.getRequestId(),
                    defaultText(envelope.getChannel(), "web"), prompt, now()));
            sessionStore.markProcessing(metadata.sessionId(), true);
            teamConversationService.chat(metadata, envelope.getRequestId(),
                    defaultText(envelope.getChannel(), "web"), prompt, params(envelope),
                    payload -> sendTeamEvent(active, payload)).whenComplete((outcome, error) -> {
                        Throwable cause = error == null ? null : unwrap(error);
                        String code = cause instanceof TeamConversationService.TeamConversationException teamError
                                ? teamError.code() : "TEAM_EXECUTION_ERROR";
                        String message = cause == null ? null : cause.getMessage();
                        if (cause == null && outcome != null && "failed".equals(outcome.state())) {
                            code = defaultText(outcome.errorCode(), "TEAM_MEMBER_FAILED");
                            message = outcome.errorMessage();
                        }
                        String result = outcome == null ? "" : outcome.result();
                        finishTeamActive(active, active.cancelled().get(), message, code, result);
                    });
        } catch (RuntimeException error) {
            String code = error instanceof TeamConversationService.TeamConversationException teamError
                    ? teamError.code() : "TEAM_EXECUTION_ERROR";
            finishTeamActive(active, false, error.getMessage(), code);
        }
    }

    private void sendTeamEvent(ActiveTeamRequest active, Map<String, Object> payload) {
        if (active.terminal().get() || active.cancelled().get() || !active.socket().isOpen()) {
            return;
        }
        if ("chat.delta".equals(payload.get("event_type"))) {
            synchronized (active.content()) {
                active.content().append(defaultText(payload.get("content"), ""));
            }
        }
        int sequence = active.sequence().incrementAndGet();
        enrich(payload, active.sessionId(), active.envelope().getRequestId(), sequence);
        try {
            sendChunk(active.socket(), active.envelope(), active.sender(), payload, sequence, false);
        } catch (Exception error) {
            log.warn("send Team chunk failed, session_id={} seq={} msg={}",
                    active.sessionId(), sequence, error.getMessage());
            active.cancelled().set(true);
            if (teamConversationService != null) {
                teamConversationService.cancel(active.sessionId());
            }
        }
    }

    private void finishTeamActive(ActiveTeamRequest active, boolean cancelled, String error, String errorCode) {
        finishTeamActive(active, cancelled, error, errorCode, "");
    }

    private void finishTeamActive(ActiveTeamRequest active, boolean cancelled, String error,
            String errorCode, String result) {
        if (!active.terminal().compareAndSet(false, true)) {
            return;
        }
        if (error != null && !error.isBlank()) {
            Map<String, Object> failure = new LinkedHashMap<>();
            failure.put("event_type", "chat.error");
            failure.put("code", errorCode);
            failure.put("error", com.openjiuwen.swarm.common.SensitiveDataFilter.sanitize(error));
            sendTeamTerminal(active, failure, false);
        }
        String streamed;
        synchronized (active.content()) {
            streamed = active.content().toString();
        }
        String content = result == null || result.isBlank() ? streamed : result;
        Map<String, Object> terminal = new LinkedHashMap<>();
        terminal.put("event_type", "chat.final");
        terminal.put("content", content);
        terminal.put("is_complete", true);
        terminal.put("cancelled", cancelled);
        sendTeamTerminal(active, terminal, true);
        try {
            String status = cancelled ? "cancelled" : error == null || error.isBlank() ? "complete" : "error";
            sessionStore.appendHistory(active.sessionId(), HistoryRecord.assistant(
                    active.envelope().getRequestId(), defaultText(active.envelope().getChannel(), "web"),
                    content, now(), status, "", 0.0D,
                    Map.of("mode", "team", "team_id", active.teamName())));
            sessionStore.markProcessing(active.sessionId(), false);
            kvCacheExecutionFinished(active.sessionId(), !cancelled && "complete".equals(status));
        } finally {
            releaseTeam(active);
        }
    }

    private void sendTeamTerminal(ActiveTeamRequest active, Map<String, Object> payload, boolean complete) {
        int sequence = active.sequence().incrementAndGet();
        enrich(payload, active.sessionId(), active.envelope().getRequestId(), sequence);
        try {
            if (active.socket().isOpen()) {
                sendChunk(active.socket(), active.envelope(), active.sender(), payload, sequence, complete);
            }
        } catch (Exception sendError) {
            log.warn("send Team terminal failed, session_id={} msg={}",
                    active.sessionId(), sendError.getMessage());
        }
    }

    private void releaseTeam(ActiveTeamRequest active) {
        activeTeamSessions.remove(active.sessionId(), active);
        Set<String> sessions = connectionSessions.get(active.socket().getId());
        if (sessions != null) {
            sessions.remove(active.sessionId());
            if (sessions.isEmpty()) {
                connectionSessions.remove(active.socket().getId(), sessions);
            }
        }
    }

    private void finishActive(ActiveRequest active, boolean cancelled, String error) {
        finishActive(active, cancelled, error, "AGENT_STREAM_ERROR");
    }

    private void finishActive(ActiveRequest active, boolean cancelled, String error, String errorCode) {
        if (!active.terminal().compareAndSet(false, true)) {
            return;
        }
        active.mapper().closePendingTools(cancelled).forEach(payload -> sendActive(active, payload, false));
        if (error != null && !error.isBlank()) {
            sendActive(active, active.mapper().errorEvent(errorCode, error), false);
        }
        if (error == null || error.isBlank()) {
            active.mapper().fallbackUsageEvent().ifPresent(payload -> sendActive(active, payload, false));
        }
        sendActive(active, active.mapper().finalEvent(cancelled), true);
        try {
            persistAssistant(active.sessionId(), active.envelope(), active.mapper(), cancelled, error);
            completeCodeTurn(active.codeTurn(), active.envelope().getRequestId(), cancelled, error);
            kvCacheExecutionFinished(active.sessionId(), !cancelled && (error == null || error.isBlank()));
        } finally {
            if (active.resumeInteraction()) {
                pendingInteractions.remove(active.sessionId());
            }
            release(active.sessionId(), active);
        }
    }

    private void pauseForInteraction(ActiveRequest active, Object interruptData) {
        if (!active.terminal().compareAndSet(false, true)) {
            return;
        }
        PendingInteraction pending = PendingInteraction.from(interruptData, active.mapper(),
                active.envelope().getRequestId(), active.codeTurn());
        pendingInteractions.put(active.sessionId(), pending);
        // End this transport stream while retaining the pending approval; resuming owns a new stream.
        sendActive(active, pending.visibleEvent(), true);
        try {
            persistToolEvents(active.sessionId(), active.envelope(), active.mapper());
            sessionStore.markProcessing(active.sessionId(), false);
        } finally {
            release(active.sessionId(), active);
        }
    }

    private void sendActive(ActiveRequest active, Map<String, Object> payload, boolean complete) {
        if (!active.socket().isOpen()) {
            return;
        }
        int sequence = active.sequence().incrementAndGet();
        enrich(payload, active.sessionId(), active.envelope().getRequestId(), sequence);
        persistContextUsage(active.sessionId(), payload);
        // Off the orchestrator/runner thread: hand off to the bounded sender executor so
        // long downstream stalls in session.sendMessage() cannot back-pressure the LLM
        // stream. The per-connection ConcurrentWebSocketSessionDecorator provides the
        // actual bounded queue + send time limit.
        active.outbound().execute(() -> {
            try {
                sendChunk(active.socket(), active.envelope(), active.sender(), payload, sequence, complete);
            } catch (Exception error) {
                log.warn("send chunk failed, session_id={} seq={} msg={}",
                        active.sessionId(), sequence, error.getMessage());
                active.cancelled().set(true);
                cancelRuntime(active.sessionId());
            }
        });
    }

    private void persistContextUsage(String sessionId, Map<String, Object> payload) {
        if (!"context.usage".equals(payload.get("event_type"))) {
            return;
        }
        try {
            sessionStore.saveContextUsage(sessionId, SessionContextUsage.fromMap(payload));
        } catch (UnsupportedOperationException ignored) {
            // Compatibility for embedded SessionStore implementations that predate usage persistence.
        } catch (RuntimeException error) {
            log.warn("persist context usage failed, session_id={} msg={}", sessionId, error.getMessage());
        }
    }

    private static int estimateRequestTokens(ServeRequest request) {
        int messages = ContextUtils.estimateTokens(request.getMessages());
        int identity = ContextUtils.estimateTokens(SwarmPromptTemplates.identityAndTaskExecution());
        int responseRules = ContextUtils.estimateTokens(SwarmPromptTemplates.responseRules());
        return messages + identity + responseRules;
    }

    private void persistAssistant(String sessionId, E2AEnvelope envelope, QueryChunkEventMapper mapper,
            boolean cancelled, String error) {
        String status = cancelled ? "cancelled" : error == null || error.isBlank() ? "complete" : "error";
        try {
            persistToolEvents(sessionId, envelope, mapper);
            Map<String, Object> terminalDetails = new LinkedHashMap<>();
            terminalDetails.put("stream_id", envelope.getRequestId());
            terminalDetails.put("sequence", mapper.toolEvents().size() + 1);
            terminalDetails.put("cancelled", cancelled);
            if (error != null && !error.isBlank()) {
                terminalDetails.put("error", com.openjiuwen.swarm.common.SensitiveDataFilter.sanitize(error));
            }
            sessionStore.appendHistory(sessionId, HistoryRecord.assistant(envelope.getRequestId(),
                    defaultText(envelope.getChannel(), "web"), mapper.text(), now(), status,
                    mapper.pendingReasoning(), mapper.reasoningUpdatedAt(), terminalDetails));
        } finally {
            try {
                sessionStore.markProcessing(sessionId, false);
            } catch (RuntimeException ignored) {
                // Preserve the original stream result when best-effort metadata cleanup fails.
            }
        }
    }

    private void persistToolEvents(String sessionId, E2AEnvelope envelope, QueryChunkEventMapper mapper) {
        int ordinal = 0;
        for (Map<String, Object> event : mapper.toolEvents()) {
            Map<String, Object> persisted = new LinkedHashMap<>(event);
            persisted.put("stream_id", envelope.getRequestId());
            persisted.put("sequence", ordinal + 1);
            sessionStore.appendHistory(sessionId, HistoryRecord.toolEvent(envelope.getRequestId(),
                    defaultText(envelope.getChannel(), "web"), persisted, ordinal++));
        }
    }

    private ProjectDiffService.TurnCapture beginCodeTurn(SessionMetadata metadata, E2AEnvelope envelope,
            String prompt) {
        if (projectDiffService == null || !"code".equals(metadata.workMode()) || metadata.projectDir().isBlank()) {
            return null;
        }
        try {
            ProjectMetadata project = new ProjectMetadata(metadata.projectId(), metadata.projectId(),
                    metadata.projectDir(), false, 0, false, 0.0D, 0.0D, "code", Map.of());
            return projectDiffService.beginTurn(metadata.sessionId(), project, envelope.getRequestId(),
                    envelope.getRequestId() + ":user", prompt);
        } catch (ProjectGitException error) {
            log.debug("Code turn diff capture unavailable, session_id={} code={}",
                    metadata.sessionId(), error.code());
            return null;
        }
    }

    private void completeCodeTurn(ProjectDiffService.TurnCapture capture, String requestId,
            boolean cancelled, String error) {
        if (projectDiffService == null || capture == null) {
            return;
        }
        String status = cancelled ? "partial" : error == null || error.isBlank() ? "completed" : "failed";
        try {
            projectDiffService.completeTurn(capture, requestId + ":assistant", status);
        } catch (ProjectGitException failure) {
            log.warn("Code turn diff persistence failed, session_id={} code={}",
                    capture.sessionId(), failure.code());
        }
    }

    private void release(String sessionId, ActiveRequest active) {
        com.openjiuwen.swarm.agents.harness.common.rails.ResumedToolEvents.unbind(sessionId, active);
        activeSessions.remove(sessionId, active);
        String connectionId = active.socket().getId();
        Set<String> sessions = connectionSessions.get(connectionId);
        if (sessions != null) {
            sessions.remove(sessionId);
            if (sessions.isEmpty()) {
                connectionSessions.remove(connectionId, sessions);
            }
        }
    }

    private void cancelRuntime(String sessionId) {
        ServeOrchestrator orchestrator = orchestratorProvider.getIfAvailable();
        if (orchestrator != null) {
            orchestrator.cancelActive(sessionId);
        }
    }

    /**
     * Carry the chat request's stored image attachments on the latest ServeRequest
     * user message so the runtime forwards them to the agent invoke extras, where
     * {@code MultimodalImageRail} picks them up.
     *
     * <p>Translates Python's {@code _prepare_multimodal_image_inputs}: image files
     * come from the request params ({@code media_items} plus
     * {@code files.uploaded_images}); Java has no per-task ContextVar, so the records
     * ride on the last user message metadata instead.
     */
    private void attachMultimodalImageMetadata(ServeRequest request, List<Map<String, Object>> imageFiles) {
        if (imageFiles.isEmpty()) {
            return;
        }
        if (UserPromptBuilder.attachImageFilesToLastUserMessage(request.getMessages(), imageFiles)) {
            log.info("[E2ARequestDispatcher] Prepared {} image attachment(s) "
                    + "for Core multimodal model-call injection", imageFiles.size());
        }
    }

    /**
     * Build the history event-payload fragment that re-renders uploaded images
     * after a restart. Only path-based metadata is persisted — never base64
     * payloads; the WebUI re-fetches the bytes through {@code /file-api/raw-file}.
     *
     * @param imageFiles normalized image-file records from the request params
     * @return payload entries to merge into the user history record, empty when
     *         the turn carries no images
     */
    private static Map<String, Object> historyMediaPayload(List<Map<String, Object>> imageFiles) {
        if (imageFiles.isEmpty()) {
            return Map.of();
        }
        List<Map<String, Object>> mediaItems = new ArrayList<>();
        for (Map<String, Object> imageFile : imageFiles) {
            Map<String, Object> item = new LinkedHashMap<>();
            for (String key : List.of("type", "filename", "path", "mime_type", "size_bytes")) {
                Object value = imageFile.get(key);
                if (value != null) {
                    item.put(key, value);
                }
            }
            mediaItems.add(item);
        }
        return Map.of("media_items", List.copyOf(mediaItems));
    }

    private static List<Map<String, Object>> conversationMessages(List<HistoryRecord> previous, Object userText) {
        List<Map<String, Object>> messages = new ArrayList<>();
        List<Map<String, Object>> pendingToolCalls = new ArrayList<>();
        StringBuilder pendingToolReasoning = new StringBuilder();
        java.util.Set<String> emittedToolCallIds = new java.util.HashSet<>();
        for (HistoryRecord record : previous) {
            if ("user".equals(record.role())) {
                flushToolCalls(messages, pendingToolCalls, emittedToolCallIds, pendingToolReasoning);
                if (!record.content().isBlank()) {
                    messages.add(Map.of("role", "user", "content", record.content()));
                }
                continue;
            }
            if ("chat.tool_call".equals(record.eventType())) {
                Map<String, Object> call = openAiToolCall(record.eventPayload());
                if (!call.isEmpty()) {
                    pendingToolCalls.add(call);
                }
                if (!record.reasoningContent().isBlank()) {
                    pendingToolReasoning.append(record.reasoningContent());
                }
                continue;
            }
            if ("chat.tool_result".equals(record.eventType())) {
                flushToolCalls(messages, pendingToolCalls, emittedToolCallIds, pendingToolReasoning);
                String toolCallId = firstText(record.eventPayload(), "tool_call_id", "toolCallId", "id");
                if (!toolCallId.isBlank() && emittedToolCallIds.contains(toolCallId)) {
                    Map<String, Object> toolMessage = new LinkedHashMap<>();
                    toolMessage.put("role", "tool");
                    toolMessage.put("tool_call_id", toolCallId);
                    toolMessage.put("content", firstText(record.eventPayload(), "result", "content", "output"));
                    messages.add(toolMessage);
                }
                continue;
            }
            flushToolCalls(messages, pendingToolCalls, emittedToolCallIds, pendingToolReasoning);
            if (!record.content().isBlank() || !record.reasoningContent().isBlank()) {
                Map<String, Object> assistant = new LinkedHashMap<>();
                assistant.put("role", "assistant");
                assistant.put("content", record.content());
                if (!record.reasoningContent().isBlank()) {
                    assistant.put("reasoning_content", record.reasoningContent());
                }
                messages.add(assistant);
            }
        }
        flushToolCalls(messages, pendingToolCalls, emittedToolCallIds, pendingToolReasoning);
        messages.add(Map.of("role", "user", "content", userText));
        return messages;
    }

    private static UserTurnRec userTurn(SessionMetadata metadata, E2AEnvelope envelope, String userText) {
        Map<String, Object> request = params(envelope);
        Map<String, Object> files = stringMap(request.get("files"));
        List<String> trustedDirectories = stringList(request.get("trusted_dirs"));
        List<String> skills = stringList(request.get("skills"));
        Map<String, Object> permission = new LinkedHashMap<>();
        permission.put("principal", defaultText(envelope.getUserId(), metadata.userId()));
        permission.put("scopes", List.of("command:*"));
        return new UserTurnRec(userText, defaultText(envelope.getChannel(), "web"),
                defaultText(request.get("preferred_response_language"),
                        defaultText(request.get("language"), "zh")),
                files, trustedDirectories, skills, envelope.getChannelContext(), metadata.sessionId(),
                metadata.projectId(), metadata.projectDir(), metadata.mode(), metadata.workMode(),
                permission, null);
    }

    private static Map<String, Object> stringMap(Object value) {
        if (!(value instanceof Map<?, ?> source)) {
            return Map.of();
        }
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, item) -> result.put(String.valueOf(key), item));
        return result;
    }

    private static List<String> stringList(Object value) {
        if (!(value instanceof List<?> source)) {
            return List.of();
        }
        return source.stream().map(String::valueOf).filter(item -> !item.isBlank()).toList();
    }

    private static void flushToolCalls(List<Map<String, Object>> messages,
            List<Map<String, Object>> pendingToolCalls, java.util.Set<String> emittedToolCallIds,
            StringBuilder reasoning) {
        if (pendingToolCalls.isEmpty()) {
            return;
        }
        Map<String, Object> assistant = new LinkedHashMap<>();
        assistant.put("role", "assistant");
        assistant.put("content", "");
        assistant.put("tool_calls", List.copyOf(pendingToolCalls));
        if (!reasoning.isEmpty()) {
            assistant.put("reasoning_content", reasoning.toString());
        }
        messages.add(assistant);
        for (Map<String, Object> call : pendingToolCalls) {
            String id = text(call.get("id"));
            if (!id.isBlank()) {
                emittedToolCallIds.add(id);
            }
        }
        pendingToolCalls.clear();
        reasoning.setLength(0);
    }

    private static Map<String, Object> openAiToolCall(Map<String, Object> payload) {
        Object nested = payload.get("tool_call");
        Map<?, ?> call = nested instanceof Map<?, ?> map ? map : payload;
        String id = firstText(call, "id", "tool_call_id", "toolCallId");
        String name = firstText(call, "name", "tool_name");
        if (id.isBlank() || name.isBlank()) {
            return Map.of();
        }
        Object arguments = call.get("arguments");
        String serializedArguments;
        if (arguments instanceof String value) {
            serializedArguments = value;
        } else {
            serializedArguments = com.openjiuwen.swarm.common.Json.stringify(arguments == null ? Map.of() : arguments);
        }
        return Map.of("id", id, "type", defaultText(call.get("type"), "function"),
                "function", Map.of("name", name, "arguments", serializedArguments));
    }

    private static String firstText(Map<?, ?> map, String... keys) {
        for (String key : keys) {
            Object value = map.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                return String.valueOf(value);
            }
        }
        return "";
    }

    private static RuntimePromptContext runtimePromptContext(SessionMetadata metadata, E2AEnvelope envelope) {
        Map<String, Object> request = params(envelope);
        String language = defaultText(request.get("preferred_response_language"),
                defaultText(request.get("language"), "zh-CN"));
        List<String> availableModels = ModelConfiguration.profiles().stream()
                .filter(ModelConfiguration.ModelProfile::configured)
                .map(ModelConfiguration.ModelProfile::modelName).distinct().toList();
        Path projectDirectory = projectDirectory(metadata.projectDir(), metadata.sessionId());
        return new RuntimePromptContext(metadata.sessionId(), defaultText(metadata.model(), modelName()),
                availableModels, metadata.mode(), metadata.workMode(), language,
                defaultText(envelope.getChannel(), metadata.channelId()), projectDirectory,
                Paths.getAgentWorkspaceDir(), Paths.getConfigDir(), Paths.getAgentSkillsDir());
    }

    private static void applySessionWorkspace(ServeRequest request, SessionMetadata session) {
        Map<String, Object> metadata = request.getMetadata() == null
                ? new LinkedHashMap<>() : new LinkedHashMap<>(request.getMetadata());
        metadata.put("project_id", session.projectId());
        metadata.put("project_dir", projectDirectory(session.projectDir(), session.sessionId()).toString());
        metadata.put("workspace_dir", metadata.get("project_dir"));
        metadata.put("mode", session.mode());
        metadata.put("work_mode", session.workMode());
        request.setMetadata(metadata);
    }

    private static Path projectDirectory(String configured, String sessionId) {
        if (configured == null || configured.isBlank()) {
            // No project bound: root the tools at the agent workspace, mirroring
            // Python 0.2.7 whose tool workspace stays at the agent data dir so
            // skills/memory/context stay visible to the model. The per-session
            // directory under projects/ remains reachable through relative paths.
            return Paths.getAgentWorkspaceDir();
        }
        try {
            return Path.of(configured.strip()).toAbsolutePath().normalize();
        } catch (InvalidPathException ignored) {
            return Paths.getAgentWorkspaceDir();
        }
    }

    private static void enrich(Map<String, Object> payload, String sessionId, String requestId, int sequence) {
        payload.put("session_id", sessionId);
        payload.put("request_id", requestId);
        payload.put("seq", sequence);
        payload.put("stream_id", requestId);
    }

    private static String queryText(E2AEnvelope envelope) {
        Object value = params(envelope).get("query");
        if (value == null) {
            value = params(envelope).get("content");
        }
        return value == null ? "" : String.valueOf(value);
    }

    /**
     * Whether the request carries file attachments that can form a valid chat
     * turn without text. The WebUI sends {@code content: ""} for image-only
     * messages; the Python chat path renders the turn from the media payload
     * instead of rejecting it, so blank text is accepted here whenever the
     * request brings multimodal images, uploaded files, or document items.
     *
     * @param envelope inbound request envelope
     * @return true when the request has attachment payloads beside the text
     */
    private static boolean requestCarriesAttachments(E2AEnvelope envelope) {
        Map<String, Object> request = params(envelope);
        if (!UserPromptBuilder.extractMultimodalImageFiles(request).isEmpty()) {
            return true;
        }
        if (!stringMap(request.get("files")).isEmpty()) {
            return true;
        }
        return request.get("media_items") instanceof List<?> items && !items.isEmpty();
    }

    private static boolean isInteractionResume(E2AEnvelope envelope) {
        Object answers = params(envelope).get("answers");
        String source = text(params(envelope).get("source"));
        return answers instanceof List<?> && (source.isBlank() || source.endsWith("_interrupt"));
    }

    private static boolean isInteractiveInterrupt(Object value) {
        if (value instanceof Map<?, ?> map) {
            if ("__interaction__".equals(text(map.get("type")))
                    || "permission_interrupt".equals(text(map.get("source")))) {
                return true;
            }
            return map.values().stream().anyMatch(E2ARequestDispatcher::isInteractiveInterrupt);
        }
        if (value instanceof Iterable<?> values) {
            for (Object item : values) {
                if (isInteractiveInterrupt(item)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Map<String, Object> approvalResults(PendingInteraction pending, Object rawAnswers) {
        boolean approved = approvalAnswer(rawAnswers);
        Map<String, Object> results = new LinkedHashMap<>();
        for (String toolCallId : pending.toolCallIds()) {
            results.put(toolCallId, approved ? "approve" : "reject");
        }
        return results;
    }

    private static boolean approvalAnswer(Object rawAnswers) {
        if (!(rawAnswers instanceof List<?> answers) || answers.isEmpty()) {
            return false;
        }
        Object first = answers.get(0);
        if (!(first instanceof Map<?, ?> answer)) {
            return false;
        }
        List<String> values = new ArrayList<>();
        Object options = answer.get("selected_options");
        if (options instanceof List<?> selected) {
            selected.forEach(value -> values.add(text(value).toLowerCase(java.util.Locale.ROOT)));
        }
        values.add(text(answer.get("custom_input")).toLowerCase(java.util.Locale.ROOT));
        if (values.stream().anyMatch(value -> java.util.Set.of(
                "reject", "deny", "no", "拒绝", "不同意", "取消").contains(value))) {
            return false;
        }
        return values.stream().anyMatch(value -> java.util.Set.of(
                "approve", "allow", "yes", "同意", "允许", "继续").contains(value));
    }

    private static String extractError(Object data) {
        if (data instanceof Map<?, ?> map) {
            Object error = map.get("error");
            if (error == null) {
                error = map.get("message");
            }
            if (error != null) {
                return String.valueOf(error);
            }
        }
        String text = QueryChunkEventMapper.extractText(data);
        return text.isBlank() ? "Agent stream failed" : text;
    }

    private static String requiredSessionId(E2AEnvelope envelope) {
        String value = defaultText(envelope.getSessionId(), text(params(envelope).get("session_id")));
        return value.isBlank() ? null : value;
    }

    private Optional<SessionMetadata> authorizedSession(E2AEnvelope envelope) {
        String sessionId = requiredSessionId(envelope);
        if (sessionId == null) {
            throw new IllegalArgumentException("session_id is required");
        }
        Optional<SessionMetadata> metadata = sessionStore.get(sessionId);
        String requester = text(envelope.getUserId());
        if (metadata.isPresent() && !requester.equals(metadata.get().userId())) {
            return Optional.empty();
        }
        return metadata;
    }

    private Optional<SessionMetadata> authorizedSession(E2AEnvelope envelope, String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("session_id is required");
        }
        Optional<SessionMetadata> metadata = sessionStore.get(sessionId);
        String requester = text(envelope.getUserId());
        if (metadata.isPresent() && !requester.equals(metadata.get().userId())) {
            return Optional.empty();
        }
        return metadata;
    }

    private SessionMetadata requiredTeamSession(E2AEnvelope envelope) {
        SessionMetadata metadata = authorizedSession(envelope)
                .orElseThrow(() -> new TeamControlService.TeamControlException(
                        "SESSION_NOT_FOUND", "session not found"));
        if (!"team".equals(metadata.mode()) || metadata.teamName().isBlank()) {
            throw new TeamControlService.TeamControlException(
                    "TEAM_NOT_BOUND", "session is not bound to a team");
        }
        return metadata;
    }

    private TeamHistoryService requireTeamHistory() {
        if (teamHistoryService == null) {
            throw new TeamControlService.TeamControlException(
                    "CAPABILITY_NOT_AVAILABLE", "Team history service is not configured");
        }
        return teamHistoryService;
    }

    private static Map<String, Object> params(E2AEnvelope envelope) {
        return envelope.getParams() == null ? Map.of() : envelope.getParams();
    }

    private static String modelName() {
        return ModelConfiguration.active().map(ModelConfiguration.ModelProfile::modelName).orElse("");
    }

    private static boolean environmentModelConfigured() {
        return ModelConfiguration.isConfigured();
    }

    private static int integer(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(text(value));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static double now() {
        return Instant.now().toEpochMilli() / 1000.0D;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static String defaultText(Object value, String fallback) {
        String normalized = text(value);
        return normalized.isEmpty() ? fallback : normalized;
    }

    private static void sendUnary(WebSocketSession socket, E2AEnvelope envelope, WireSender sender,
            boolean ok, Map<String, Object> payload) throws Exception {
        AgentResponse response = new AgentResponse(envelope.getRequestId(), defaultText(envelope.getChannel(), "web"));
        response.setOk(ok);
        response.setPayload(payload);
        sender.send(socket, WireCodec.encodeAgentResponseForWire(response, "resp-" + envelope.getRequestId(), 0));
    }

    private static void sendError(WebSocketSession socket, E2AEnvelope envelope, WireSender sender,
            String code, String message) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("code", code);
        payload.put("error", message == null ? "request failed" : message);
        sendUnary(socket, envelope, sender, false, payload);
    }

    private static void sendChunk(WebSocketSession socket, E2AEnvelope envelope, WireSender sender,
            Map<String, Object> payload, int sequence, boolean complete) throws Exception {
        AgentResponseChunk chunk = new AgentResponseChunk(envelope.getRequestId(),
                defaultText(envelope.getChannel(), "web"));
        chunk.setPayload(payload);
        chunk.setComplete(complete);
        sender.send(socket, WireCodec.encodeAgentChunkForWire(chunk,
                "resp-" + envelope.getRequestId(), sequence, true));
    }

    private record ModelSelection(ModelProfile profile, SessionMetadata metadata) {
    }

    private record ActiveRequest(String sessionId, E2AEnvelope envelope, WebSocketSession socket, WireSender sender,
            AtomicBoolean cancelled, AtomicBoolean terminal, QueryChunkEventMapper mapper, AtomicInteger sequence,
            boolean resumeInteraction, ProjectDiffService.TurnCapture codeTurn, OrderedStreamSender outbound) {
    }

    private record ActiveTeamRequest(String sessionId, String teamName, E2AEnvelope envelope,
            WebSocketSession socket, WireSender sender, AtomicBoolean cancelled, AtomicBoolean terminal,
            AtomicInteger sequence, StringBuilder content) {
    }

    private record PendingInteraction(String requestId, List<String> toolCallIds, String toolName, String message,
            ProjectDiffService.TurnCapture codeTurn) {
        private PendingInteraction {
            toolCallIds = toolCallIds == null ? List.of() : List.copyOf(toolCallIds);
            toolName = defaultText(toolName, "tool");
            message = defaultText(message, "Permission approval required for tool: " + toolName);
        }

        private static PendingInteraction from(Object value, QueryChunkEventMapper mapper, String requestId,
                ProjectDiffService.TurnCapture codeTurn) {
            List<String> ids = new ArrayList<>();
            collect(value, ids, "toolCallId", "tool_call_id");
            if (ids.isEmpty()) {
                mapper.toolEvents().stream().map(event -> text(event.get("tool_call_id")))
                        .filter(id -> !id.isBlank()).reduce((first, second) -> second).ifPresent(ids::add);
            }
            if (ids.isEmpty()) {
                ids.add(requestId + ":tool");
            }
            String tool = find(value, "toolName", "tool_name");
            if (tool.isBlank()) {
                tool = mapper.toolEvents().stream().map(event -> text(event.get("tool_name")))
                        .filter(name -> !name.isBlank()).reduce((first, second) -> second).orElse("tool");
            }
            return new PendingInteraction(requestId, ids.stream().distinct().toList(), tool,
                    find(value, "message"), codeTurn);
        }

        private Map<String, Object> visibleEvent() {
            Map<String, Object> optionApprove = Map.of("label", "允许", "value", "approve",
                    "description", "执行这一次工具调用");
            Map<String, Object> optionReject = Map.of("label", "拒绝", "value", "reject",
                    "description", "拒绝这一次工具调用");
            Map<String, Object> question = Map.of("header", "工具权限", "question", message,
                    "options", List.of(optionApprove, optionReject), "multi_select", false);
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("event_type", "chat.ask_user_question");
            event.put("source", "permission_interrupt");
            event.put("questions", List.of(question));
            event.put("tool_name", toolName);
            event.put("tool_call_ids", toolCallIds);
            return event;
        }

        private static void collect(Object value, List<String> destination, String... keys) {
            if (value instanceof Map<?, ?> map) {
                for (String key : keys) {
                    String found = text(map.get(key));
                    if (!found.isBlank()) {
                        destination.add(found);
                    }
                }
                map.values().forEach(child -> collect(child, destination, keys));
            } else if (value instanceof Iterable<?> values) {
                values.forEach(child -> collect(child, destination, keys));
            }
        }

        private static String find(Object value, String... keys) {
            if (value instanceof Map<?, ?> map) {
                for (String key : keys) {
                    String direct = text(map.get(key));
                    if (!direct.isBlank()) {
                        return direct;
                    }
                }
                for (Object child : map.values()) {
                    String nested = find(child, keys);
                    if (!nested.isBlank()) {
                        return nested;
                    }
                }
            } else if (value instanceof Iterable<?> values) {
                for (Object child : values) {
                    String nested = find(child, keys);
                    if (!nested.isBlank()) {
                        return nested;
                    }
                }
            }
            return "";
        }
    }
}
