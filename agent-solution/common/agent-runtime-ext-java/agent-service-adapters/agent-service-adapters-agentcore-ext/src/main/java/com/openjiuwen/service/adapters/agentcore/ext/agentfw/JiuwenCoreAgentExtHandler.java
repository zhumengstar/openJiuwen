/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.agentfw;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentInstanceManager;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.ConversationBusyException;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.ExtFailureCodes;
import com.openjiuwen.service.adapters.agentcore.ext.context.RemoteResponseMetadataAccessor;
import com.openjiuwen.service.adapters.agentcore.ext.context.ResponseMetadataAccessor;
import com.openjiuwen.service.adapters.agentcore.ext.extension.AgentInstanceCustomizer;
import com.openjiuwen.service.adapters.agentcore.ext.external.ClientToolRail;
import com.openjiuwen.service.adapters.agentcore.ext.external.RemoteA2aToolInstaller;
import com.openjiuwen.service.adapters.agentcore.ext.guardrail.GuardrailAuditScope;
import com.openjiuwen.service.adapters.agentcore.ext.guardrail.GuardrailCancelSignal;
import com.openjiuwen.service.adapters.agentcore.ext.guardrail.GuardrailConfirmationHandoff.Outcome;
import com.openjiuwen.service.adapters.agentcore.ext.guardrail.GuardrailConfirmationHandoff;
import com.openjiuwen.service.adapters.agentcore.ext.guardrail.GuardrailDeepAgentInstaller;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.HttpContextBridge;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.OtelRailBinding;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.OtelRuntimeSupport;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.otel.egress.EgressContextStash;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubCloseables;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubManager;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation.LocalSysOpFallback;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation.SkillInvocationGuard;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation.SkillInvocationResource;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation.SkillStreamExecution;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.audit.AuditEventCollector;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.identity.TraceContextCarrier;
import com.openjiuwen.service.adapters.agentcore.external.ExternalSvcAdapterRegistrar;
import com.openjiuwen.service.adapters.agentcore.middleware.MiddlewareAdapterRegistrar;
import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.exception.AgentExecutionException;
import com.openjiuwen.service.spec.ext.skill.SkillInvocationReadiness;
import com.openjiuwen.service.spec.hosting.HostedAgentDefinitions;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * AgentCore handler extension that installs remote A2A tools and SkillHub skills before execution.
 *
 * <p>When {@link AgentInstanceManager} is injected (DFX-002 concurrency mode),
 * each request acquires a fresh per-Task Agent instance to avoid concurrency
 * issues in agent-core-java. The per-Task agent is passed to Runner via the
 * {@code currentTaskAgent} ThreadLocal, which is cleaned in the finally block.
 *
 * <p>Thread contract (issue #154): the parent template methods
 * {@code executeAgent} / {@code executeAgentStreaming} must run on the same
 * thread that entered {@code query} / {@code streamQuery} (the current parent
 * implementations call back synchronously). If that contract is ever broken —
 * e.g. the parent moves execution onto a pool thread — the ThreadLocal binding
 * is missing on the execution thread and the request fails with
 * {@link IllegalStateException} instead of silently degrading to the shared
 * singleton agent, which would break per-Task isolation unnoticed.
 *
 * @since 2026-06-30
 */
public class JiuwenCoreAgentExtHandler extends JiuwenCoreAgentHandler implements SkillInvocationReadiness {
    private static final Logger log = LoggerFactory.getLogger(JiuwenCoreAgentExtHandler.class);
    private static final ObjectMapper REQUEST_CONTEXT_MAPPER = new ObjectMapper();

    final ThreadLocal<Object> currentTaskAgent = new ThreadLocal<>();
    final ThreadLocal<Iterator<Object>> currentSkillStream = new ThreadLocal<>();
    private RemoteA2aToolInstaller remoteToolInstaller = RemoteA2aToolInstaller.noop();
    private IntentDeepAgentInstaller intentInstaller;
    private GuardrailDeepAgentInstaller guardrailInstaller;
    private SkillHubManager skillHubManager;
    private AgentInstanceManager agentManager;
    private SkillInvocationGuard skillInvocationGuard = new SkillInvocationGuard();
    private LocalSysOpFallback skillSysOp;
    private final ThreadLocal<SkillInvocationGuard.InvocationContext> skillPreparationContext = new ThreadLocal<>();
    private List<SkillInvocationResource> skillInvocationResources = List.of();
    private String customizationAgentId;
    private volatile List<AgentInstanceCustomizer> instanceCustomizers = List.of();
    private boolean customizationFrozen;
    private volatile boolean customizationReady;
    private volatile Throwable customizationFailure;
    private HttpContextBridge hostedHttpBridge;
    private EgressContextStash.Local hostedEgress;
    private AuditEventCollector hostedAudit;
    private TraceContextCarrier hostedCarrier;

    /**
     * Enables Solution request-scoped Session envs; disabled by default for compatibility.
     */
    @Value("${openjiuwen.service.agentcore.request-context.enabled:false}")
    private boolean requestContextEnabled;

    /** Enables request-scoped response metadata collection and export. */
    @Value("${openjiuwen.service.agentcore.response-metadata.enabled:false}")
    private boolean responseMetadataEnabled;

    /**
     * Task-level agent cache, keyed by conversationId.
     * Populated by {@link #prepareTask(ServeRequest)}, drained by
     * {@link #completeTask(Object)} with the matching token. Entries must survive across
     * handler invocations within one task (interrupt/resume: one prepareTask, many calls).
     * When an agent is present in this cache, {@link #resolveTaskAgent} returns it without
     * creating a new instance, and {@link #releaseAgentIfUnmanaged} skips the agent release.
     */
    private final ConcurrentHashMap<String, TaskAgentEntry> taskAgentCache = new ConcurrentHashMap<>();

    public JiuwenCoreAgentExtHandler(Object agent) {
        super(requireAgentInstance(agent));
    }

    public JiuwenCoreAgentExtHandler(Object agent, MiddlewareAdapterRegistrar middlewareAdapterRegistrar) {
        super(requireAgentInstance(agent), middlewareAdapterRegistrar);
    }

    public JiuwenCoreAgentExtHandler(Object agent, ExternalSvcAdapterRegistrar externalSvcAdapterRegistrar) {
        super(requireAgentInstance(agent), externalSvcAdapterRegistrar);
    }

    public JiuwenCoreAgentExtHandler(
            Object agent, MiddlewareAdapterRegistrar middlewareAdapterRegistrar,
            ExternalSvcAdapterRegistrar externalSvcAdapterRegistrar) {
        super(requireAgentInstance(agent), middlewareAdapterRegistrar, externalSvcAdapterRegistrar);
    }

    private boolean skillInvocationProtectionEnabled() {
        return skillHubManager != null || !skillInvocationResources.isEmpty();
    }

    private void prepareSkillSysOp(Object agent) {
        if (skillSysOp != null) {
            skillSysOp.prepare(agent);
        }
    }

    @Override
    public void requireSkillsReady() {
        if (skillHubManager != null) {
            skillHubManager.requireSkillsReady();
        }
    }

    @Autowired(required = false)
    public void setSkillInvocationResources(
            List<SkillInvocationResource> resources) {
        skillInvocationResources = List.copyOf(resources);
    }

    private AutoCloseable acquireSkillExecutionResources(Object agent, ServeRequest request) {
        if (skillHubManager != null && skillInvocationResources.isEmpty()) {
            SysOperation execution = null;
            if (agent instanceof DeepAgent deep && deep.getConfig() != null) {
                execution = deep.getConfig().getSysOperation();
            }
            Object core = agent instanceof DeepAgent deep ? deep.getAgent() : agent;
            if (
                    execution == null && core instanceof BaseAgent base
                    && base.getConfig() instanceof ReActAgentConfig config
                            && config.getSysOperationId() != null) {
                execution = Runner.resourceMgr().getSysOperation(config.getSysOperationId());
            }
            if (execution != null && execution.getMode() == OperationMode.SANDBOX) {
                throw new IllegalStateException(
                        "Managed SANDBOX skills require a" + " business" + " SkillInvocationResource owner");
            }
        }
        List<AutoCloseable> acquired = new ArrayList<>();
        try {
            for (var resource : skillInvocationResources) {
                acquired.add(resource.acquire(agent, request.getConversationId()));
            }
        } catch (RuntimeException | Error failure) {
            for (int i = acquired.size() - 1; i >= 0; i--) {
                SkillHubCloseables.closeSuppressing(acquired.get(i), failure);
            }
            throw failure;
        }
        return () -> {
            Exception failure = null;
            for (int i = acquired.size() - 1; i >= 0; i--) {
                Optional<Exception> closeFailure = SkillHubCloseables.close(acquired.get(i));
                if (closeFailure.isPresent()) {
                    if (failure == null) {
                        failure = closeFailure.get();
                    } else {
                        failure.addSuppressed(closeFailure.get());
                    }
                }
            }
            if (failure instanceof IOException ioFailure) {
                throw ioFailure;
            }
            if (failure instanceof RuntimeException runtimeFailure) {
                throw runtimeFailure;
            }
            if (failure != null) {
                throw new IllegalStateException("Skill invocation resources could not be released", failure);
            }
        };
    }

    @Autowired(required = false)
    public void setSkillInvocationGuard(SkillInvocationGuard guard) {
        skillInvocationGuard = Objects.requireNonNull(guard, "guard");
    }

    @Autowired(required = false)
    public void setSkillSysOpFallback(LocalSysOpFallback fallback) {
        this.skillSysOp = Objects.requireNonNull(fallback, "fallback");
    }

    /**
     * Binds remote tool installation before execution; hosted assembly may replace the global binding.
     *
     * @param remoteToolInstaller installer for this handler's effective remote catalog
     */
    @Autowired(required = false)
    public void setRemoteA2aToolInstaller(RemoteA2aToolInstaller remoteToolInstaller) {
        this.remoteToolInstaller = Objects.requireNonNull(remoteToolInstaller, "remoteToolInstaller");
    }

    /**
     * Binds Intent installation before execution; hosted assembly may supply an independent catalog.
     *
     * @param intentInstaller installer with matching candidates and delegation directory
     */
    @Autowired(required = false)
    public void setIntentDeepAgentInstaller(IntentDeepAgentInstaller intentInstaller) {
        this.intentInstaller = Objects.requireNonNull(intentInstaller, "intentInstaller");
    }

    /**
     * Injects the guardrail installer when the tool safety guardrail is switched on. Null when the
     * switch is off - the guardrail chain is then never installed.
     *
     * @param guardrailInstaller
     *            the guardrail installer bean, or null when the guardrail is off
     */
    @Autowired(required = false)
    void setGuardrailDeepAgentInstaller(GuardrailDeepAgentInstaller guardrailInstaller) {
        this.guardrailInstaller = Objects.requireNonNull(guardrailInstaller, "guardrailInstaller");
    }

    /**
     * Inject the SkillHubManager when the SkillHub chain is active (enabled=true and provider present). Null when
     * inactive - handler runs without skills.
     *
     * @param skillHubManager
     *            the SkillHub manager bean, or null when middleware is inactive
     */
    @Autowired(required = false)
    void setSkillHubManager(SkillHubManager skillHubManager) {
        this.skillHubManager = skillHubManager;
    }

    /**
     * Explicitly pairs this handler with its task-agent factory manager.
     * Hosted handlers never infer this pairing from a global manager bean.
     *
     * @param agentManager manager dedicated to this handler, or null for singleton execution
     */
    public synchronized void setAgentManager(AgentInstanceManager agentManager) {
        if (customizationFrozen && !instanceCustomizers.isEmpty()) {
            throw new IllegalStateException("Cannot change the agent manager after customization startup");
        }
        this.agentManager = agentManager;
    }

    /**
     * Binds business identity and ordered customizers before startup.
     * Hosted assembly supplies the entry ID instead of the global service ID.
     *
     * @param agentId logical business agent ID; required when customizers are present
     * @param customizers ordered callbacks, copied and frozen on first start
     */
    public synchronized void configureInstanceCustomization(String agentId, List<AgentInstanceCustomizer> customizers) {
        if (customizationFrozen) {
            throw new IllegalStateException("Instance customization is frozen after the first start");
        }
        customizationAgentId = agentId;
        instanceCustomizers = List.copyOf(customizers);
    }

    @Autowired
    void injectInstanceCustomizers(
            ObjectProvider<AgentInstanceCustomizer> customizers, ListableBeanFactory beans,
            @Value("${openjiuwen.service.agent-id:}") String agentId) {
        // Hosted definitions can depend on this bean; inspect their type without creating them.
        if (beans.getBeanNamesForType(HostedAgentDefinitions.class, true, false).length == 0) {
            configureInstanceCustomization(agentId, customizers.orderedStream().toList());
        }
    }

    @Autowired
    void injectLegacyAgentManager(ObjectProvider<AgentInstanceManager> managers, ListableBeanFactory beans) {
        // Inspect definitions without constructing the registration bean, which itself consumes this handler.
        if (beans.getBeanNamesForType(HostedAgentDefinitions.class, true, false).length == 0 && agentManager == null) {
            agentManager = managers.getIfAvailable();
        }
    }

    /**
     * Returns the manager paired with this hosted handler.
     *
     * @return explicitly paired manager, for startup ownership validation
     */
    public AgentInstanceManager hostedAgentManager() {
        return agentManager;
    }

    /**
     * Returns the SkillHub manager borrowed by this handler.
     *
     * @return borrowed SkillHub manager, for shared lifecycle assembly
     */
    public SkillHubManager hostedSkillHubManager() {
        return skillHubManager;
    }

    /**
     * Binds framework-owned local observers once during startup assembly.
     *
     * @param bridge instance HTTP context bridge
     * @param egress instance egress context stash
     * @param audit instance audit collector, or null
     * @param carrier instance trace carrier, or null
     */
    public void bindHostedObservation(
            HttpContextBridge bridge, EgressContextStash.Local egress, AuditEventCollector audit,
            TraceContextCarrier carrier) {
        if (hostedEgress != null) {
            throw new IllegalStateException("Hosted observation is already bound");
        }
        hostedHttpBridge = Objects.requireNonNull(bridge);
        hostedEgress = Objects.requireNonNull(egress);
        hostedAudit = audit;
        hostedCarrier = carrier;
    }

    @Override
    public synchronized void start() {
        if (customizationFrozen && !instanceCustomizers.isEmpty()) {
            requireCustomizationReady();
            return;
        }
        customizationFrozen = true;
        try {
            if (!instanceCustomizers.isEmpty() && (customizationAgentId == null || customizationAgentId.isBlank())) {
                throw new IllegalStateException("Instance customization requires a non-blank business agent ID");
            }
            startRuntime();
            if (!instanceCustomizers.isEmpty()) {
                if (agentManager == null) {
                    initializeAgent(getAgent());
                } else {
                    agentManager.setAgentInitializer(this::initializeAgent);
                }
                customizationReady = true;
            }
        } catch (RuntimeException | Error failure) {
            customizationFailure = failure;
            // The host's existing lifecycle remains responsible for shutdown.
            throw failure;
        }
    }

    private void startRuntime() {
        if (skillHubManager != null && !isHostedRuntime()) {
            // Layered failure semantics:
            // - provider.start() config failures: thrown (fail fast)
            // - required auth/access/lookup failures: thrown (fail fast)
            // - download/integrity-check failures: degraded + retried in
            // background inside Manager.start() (never reach here)
            // Any exception from skillHubManager.start() propagates and blocks
            // super.start(), so the Agent card never becomes ready.
            skillHubManager.start();
        }
        super.start();
    }

    private void initializeAgent(Object actualAgent) {
        if (!(actualAgent instanceof BaseAgent) && !(actualAgent instanceof DeepAgent)) {
            throw new IllegalArgumentException(
                    "Instance customization for agent" + " " + customizationAgentId
                    + " requires BaseAgent or DeepAgent, got" + " "
                            + (actualAgent == null ? "null" : actualAgent.getClass().getName()));
        }
        prepareAgentForExecution(actualAgent);
        for (AgentInstanceCustomizer customizer : instanceCustomizers) {
            customizer.configureHost(customizationAgentId, actualAgent);
        }
        prepareSkillSysOp(actualAgent);
        if (actualAgent instanceof DeepAgent deep) {
            deep.ensureInitialized();
        }
        for (AgentInstanceCustomizer customizer : instanceCustomizers) {
            customizer.customize(customizationAgentId, actualAgent);
        }
        prepareSkillSysOp(actualAgent);
    }

    private void requireCustomizationReady() {
        if (!instanceCustomizers.isEmpty() && !customizationReady) {
            throw new IllegalStateException(
                    "Instance customization is not ready for agent" + " " + customizationAgentId, customizationFailure);
        }
    }

    @Override
    public void stop() {
        if (skillHubManager != null && !isHostedRuntime()) {
            try {
                skillHubManager.stop();
            } catch (IllegalStateException ex) {
                log.warn("SkillHub stop failed reason={}", ex.getMessage());
            }
        }
        super.stop();
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        requireSkillsReady();
        boolean isCancel = GuardrailConfirmationHandoff.apply(request) == Outcome.CANCELLED;
        Object agent = resolveTaskAgent(request);
        // Registered here, not deeper: the guardrail's audit callback fires inside the agent loop, where
        // the request is out of scope and agent-core runs on threads of its own.
        try (
                var usage = skillInvocationGuard
                .begin(
                skillAgentIdentity(agent), null,
                () -> acquireSkillExecutionResources(agent, request)); var auditScope = GuardrailAuditScope
                .open(request)) {
            skillPreparationContext.set(usage.context());
            prepareSkillSysOp(agent);
            prepareAgentForExecution(agent);
            installBeforeRun(agent);
            OtelRailBinding otelBinding = bindOtel(agent, request);
            try (var binding = ClientToolRail.bind(agent, request)) {
                currentTaskAgent.set(agent);
                try {
                    super.streamQuery(request, isCancel ? GuardrailCancelSignal.onStream(observer) : observer);
                } finally {
                    finishSkillStream();
                }
            } finally {
                closeOtelQuietly(otelBinding);
            }
        } finally {
            skillPreparationContext.remove();
            currentTaskAgent.remove();
            releaseAgentIfUnmanaged(request, agent);
        }
    }

    @Override
    public QueryResponse query(ServeRequest request) {
        requireSkillsReady();
        boolean isCancel = GuardrailConfirmationHandoff.apply(request) == Outcome.CANCELLED;
        Object agent = resolveTaskAgent(request);
        try (
                var usage = skillInvocationGuard
                .begin(
                skillAgentIdentity(agent), null,
                () -> acquireSkillExecutionResources(agent, request)); var auditScope = GuardrailAuditScope
                .open(request)) {
            skillPreparationContext.set(usage.context());
            prepareSkillSysOp(agent);
            prepareAgentForExecution(agent);
            installBeforeRun(agent);
            OtelRailBinding otelBinding = bindOtel(agent, request);
            try (var binding = ClientToolRail.bind(agent, request)) {
                currentTaskAgent.set(agent);
                try {
                    QueryResponse response = super.query(request);
                    return isCancel ? GuardrailCancelSignal.onQuery(response) : response;
                } finally {
                    finishSkillStream();
                }
            } finally {
                closeOtelQuietly(otelBinding);
            }
        } finally {
            skillPreparationContext.remove();
            currentTaskAgent.remove();
            releaseAgentIfUnmanaged(request, agent);
        }
    }

    private void closeOtelQuietly(OtelRailBinding otelBinding) {
        try {
            otelBinding.close();
        } catch (IllegalStateException | IllegalArgumentException | UnsupportedOperationException ex) {
            log.warn("OTel binding close failed reason={}", ex.getMessage());
        }
    }

    private OtelRailBinding bindOtel(Object agent, ServeRequest request) {
        if (hostedEgress != null) {
            var entry = request.getConversationId() == null ? null : hostedHttpBridge.get(request.getConversationId());
            return OtelRailBinding.bind(
                    agent, request.getConversationId(), entry == null ? null
                    : entry.getSpan(), hostedEgress, hostedAudit, hostedCarrier);
        }
        if (isHostedRuntime()) {
            return OtelRailBinding.bind(null, null, null);
        }
        // 同模块 middleware/otel：未启用时 OtelRuntimeSupport 内部返回 no-op 绑定
        return OtelRuntimeSupport.bindRequest(agent, request.getConversationId());
    }

    @Override
    protected Iterator<Object> executeAgentStreaming(
            Map<String, Object> inputs, Object session, List<StreamMode> streamModes) {
        Object actual = requireTaskAgent("executeAgentStreaming");
        prepareSkillSysOp(actual);
        boolean protectedSkillInvocation = skillInvocationProtectionEnabled();
        Iterator<Object> stream = protectedSkillInvocation
                && (actual instanceof BaseAgent || actual instanceof DeepAgent)
                ? SkillStreamExecution.run(actual, inputs, session, streamModes, skillPreparationContext.get())
                        : Runner.runAgentStreaming(actual, inputs, session, null, streamModes);
        currentSkillStream.set(stream);
        return stream;
    }

    @Override
    protected Object executeAgent(Map<String, Object> inputs, Object session) {
        Object actual = requireTaskAgent("executeAgent");
        prepareSkillSysOp(actual);
        boolean protectedSkillInvocation = skillInvocationProtectionEnabled();
        return protectedSkillInvocation
                && (actual instanceof BaseAgent || actual instanceof DeepAgent)
                ? SkillStreamExecution.invoke(actual, inputs, session, skillPreparationContext.get())
                        : Runner.runAgent(actual, inputs, session, null);
    }

    private static Object skillAgentIdentity(Object agent) {
        return agent instanceof DeepAgent deep ? deep.getAgent() : agent;
    }

    /**
     * Requests cancellation and waits for the protected raw producer to terminate before releasing
     * invocation resources. SkillStreamExecution installs this protection before Runner's postRun.
     */
    private void finishSkillStream() {
        Iterator<Object> stream = currentSkillStream.get();
        currentSkillStream.remove();
        if (stream == null) {
            return;
        }
        Thread.interrupted();
        if (stream instanceof AutoCloseable closeable) {
            SkillHubCloseables.close(closeable).ifPresent(closeFailure -> log.warn(
                    "Skill stream cancellation failed type={}", closeFailure.getClass().getSimpleName()));
        }
        while (stream.hasNext()) {
            stream.next();
        }
    }

    /**
     * Returns the per-Task agent bound by {@link #query}/{@link #streamQuery}
     * on the entering thread, failing loudly when the binding is missing.
     *
     * <p>A missing binding means the execution crossed a thread boundary inside
     * the parent template method (see the class-level thread contract). Falling
     * back to the shared singleton agent would silently break per-Task
     * isolation and reintroduce agent-core concurrency hazards, so the request
     * fails instead.
     *
     * @param executionPoint the calling template method, for diagnostics
     * @return the per-Task agent for the current request
     */
    private Object requireTaskAgent(String executionPoint) {
        Object agent = currentTaskAgent.get();
        if (agent == null) {
            throw new IllegalStateException(
                    "Per-Task agent binding lost at" + " " + executionPoint
                    + ": execution thread differs from the query/streamQuery" + " entry thread."
                            + " Refusing to fall back to the shared agent -- per-Task" + " isolation would be broken.");
        }
        return agent;
    }

    /**
     * Installs remote A2A tools, intent-based tools, and SkillHub skills on the agent before execution.
     *
     * @param agent the agent instance to install tools and skills on
     */
    protected void installBeforeRun(Object agent) {
        if (intentInstaller == null) {
            remoteToolInstaller.install(agent);
        } else {
            intentInstaller.install(agent);
            if (intentInstaller.exposeAgentCardTools()) {
                remoteToolInstaller.install(agent);
            }
        }
        if (skillHubManager != null) {
            skillHubManager.register(agent, skillPreparationContext.get());
        }
        if (guardrailInstaller != null) {
            // Last: the guardrail asserts that nothing foreign sits in its reserved priority band,
            // and that assertion only covers rails registered by the time it runs.
            guardrailInstaller.install(agent);
        }
    }

    private Object resolveTaskAgent(ServeRequest request) {
        requireCustomizationReady();
        if (agentManager != null) {
            String conversationId = request.getConversationId();
            // Reuse cached agent from prepareTask() if available
            TaskAgentEntry cached = taskAgentCache.get(conversationId);
            if (cached != null) {
                return cached.agent();
            }
            // Fallback: no prepareTask() was called (e.g., non-orchestrator path)
            try {
                return agentManager.acquire(conversationId);
            } catch (ConversationBusyException ex) {
                throw new AgentExecutionException(
                        "Conversation busy: another task is still running for this conversation",
                        new AgentFailureDescriptor(ExtFailureCodes.CONVERSATION_BUSY, null, true), ex);
            }
        }
        return getAgent();
    }

    private void releaseAgentIfUnmanaged(ServeRequest request, Object agent) {
        // Only release agent if NOT managed by prepareTask/completeTask lifecycle: managed
        // entries must survive across handler invocations (interrupt/resume — one prepareTask
        // may drive multiple streamQuery/query calls per the orchestrator contract), and are
        // released solely by completeTask (issue #473 B half redesign is runtime-line scope).
        String conversationId = request.getConversationId();
        if (agentManager != null && !taskAgentCache.containsKey(conversationId)) {
            agentManager.release(conversationId, agent);
        }
    }

    @Override
    public Optional<Object> prepareTask(ServeRequest request) {
        requireCustomizationReady();
        if (agentManager == null) {
            return Optional.empty();
            // singleton mode, nothing to do
        }
        String conversationId = request.getConversationId();
        // A cache entry here belongs to another in-flight task for the same
        // conversation — treat as a conflict instead of silently sharing the agent.
        if (taskAgentCache.containsKey(conversationId)) {
            throw busyConversation(conversationId);
        }
        try {
            Object agent = agentManager.acquire(conversationId);
            // Fresh identity token: only the caller receiving it can release
            // this entry, so a rejected task's completeTask(Optional.empty())
            // never disturbs the agent of the in-flight task owning the cache slot.
            Object token = new Object();
            taskAgentCache.put(conversationId, new TaskAgentEntry(token, agent));
            return Optional.of(token);
        } catch (ConversationBusyException ex) {
            throw busyConversation(conversationId, ex);
        }
    }

    @Override
    public void completeTask(Optional<Object> taskToken) {
        if (agentManager == null || taskToken.isEmpty()) {
            return;
            // nothing acquired for this task (busy rejection or singleton mode)
        }
        Object token = taskToken.get();
        for (Map.Entry<String, TaskAgentEntry> entry : taskAgentCache.entrySet()) {
            TaskAgentEntry cached = entry.getValue();
            if (cached.token() != token) {
                continue;
            }
            // Release from the manager first so a concurrent acquire for this
            // conversation does not observe a stale busy state; removing the cache
            // entry afterwards only briefly blocks prepareTask (conservative).
            agentManager.release(entry.getKey(), cached.agent());
            taskAgentCache.remove(entry.getKey(), cached);
            return;
        }
        // Foreign or stale token — never release resources owned by another task.
        log.warn("completeTask token does not match any active task agent cache entry -- ignored");
    }

    private static AgentExecutionException busyConversation(String conversationId) {
        return busyConversation(conversationId, null);
    }

    private static AgentExecutionException busyConversation(String conversationId, ConversationBusyException cause) {
        return new AgentExecutionException(
                "Conversation busy: another task is still running for this conversation",
                new AgentFailureDescriptor(ExtFailureCodes.CONVERSATION_BUSY, null, true),
                cause != null ? cause
                        : new ConversationBusyException(
                                "Conversation already has an active agent: " + conversationId));
    }

    /**
     * Determines whether request handling should use a request-scoped Session.
     *
     * @param request request being handled; the extension uses the configured switch
     * @return true when request context injection is enabled; false otherwise
     */
    @Override
    protected boolean useRequestScopedSession(ServeRequest request) {
        return requestContextEnabled || responseMetadataEnabled;
    }

    /**
     * Adds the Solution-only request context snapshot to the request-scoped Session env.
     *
     * @param request request whose context is added when the feature is enabled
     * @return the default Runtime envs, optionally extended with the request context snapshot
     */
    @Override
    protected Map<String, Object> requestSessionEnvs(ServeRequest request) {
        Map<String, Object> envs = super.requestSessionEnvs(request);
        if (requestContextEnabled) {
            String snapshot = encodeRequestContext(request);
            if (!snapshot.isBlank()) {
                envs.put("runtime.request_context", snapshot);
            }
        }
        if (responseMetadataEnabled) {
            ResponseMetadataAccessor.initialize(envs);
            envs.put(RemoteResponseMetadataAccessor.REMOTE_RESPONSE_METADATA,
                    request.getRemoteResponseMetadata() == null ? Map.of() : request.getRemoteResponseMetadata());
        }
        return envs;
    }

    /**
     * Exports only the successful request's isolated response metadata.
     *
     * @param session completed request session
     * @return response metadata collected by the request
     */
    @Override
    protected Map<String, Object> responseMetadata(Object session) {
        return responseMetadataEnabled ? ResponseMetadataAccessor.snapshot(session) : Map.of();
    }

    /**
     * Serializes the existing ServeRequest without defining a second request model.
     *
     * @param request request to serialize
     * @return the JSON request snapshot, or an empty string when request is null
     * @throws IllegalStateException if the request cannot be serialized
     */
    private static String encodeRequestContext(ServeRequest request) {
        if (request == null) {
            return "";
        }
        try {
            return REQUEST_CONTEXT_MAPPER.writeValueAsString(request);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to encode request context", ex);
        }
    }

    private static Object requireAgentInstance(Object agent) {
        Objects.requireNonNull(agent, "agent");
        if (agent instanceof String) {
            throw new IllegalArgumentException("JiuwenCoreAgentExtHandler requires an agent instance, not agent id");
        }
        return agent;
    }

    /**
     * Cache value binding a cached agent to the token of the task that owns it.
     */
    private record TaskAgentEntry(Object token, Object agent) {
    }
}
