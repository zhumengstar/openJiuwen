/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness;

import com.openjiuwen.extensions.trajectory.RunSpans;
import com.openjiuwen.extensions.trajectory.TrajectorySpanContext;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.common.trajectory.TrajectoryRuntime;
import com.openjiuwen.swarm.common.trajectory.TrajectorySettings;
import com.openjiuwen.swarm.common.trajectory.TrajectoryStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Single-agent / coding-agent observability lifecycle.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.agent_observability}.
 *
 * <p>Tracks whether observability is currently active so we can detect config
 * toggles (enabled → disabled or vice-versa) and init/shutdown accordingly
 * on each single-agent request. Enabling covers the trajectory UI pipeline as
 * well: when {@code trajectory_ui.enabled} or {@code agent_observability.enabled}
 * is set, the Agent Core trajectory provider and the swarm sink router both
 * start, and run-root spans open per request through {@link RunSpans}.
 */
public final class AgentObservability {

    private static final Logger LOG = LoggerFactory.getLogger(AgentObservability.class);

    private static volatile boolean agentObservabilityActive = false;
    private static volatile boolean forceEverEnabled = false;

    static final String SINGLE_AGENT_TEAM_NAME = "single-agent";

    private static final Map<String, RunSpanHandle> ROOT_SPANS = new ConcurrentHashMap<>();

    private AgentObservability() {
    }

    /**
     * Synchronize single-agent observability state with current config.
     *
     * <p>Called before each agent run so that hot-reloading the
     * {@code agent_observability.enabled} and {@code trajectory_ui.enabled}
     * flags takes effect immediately.</p>
     */
    public static void syncAgentObservability(boolean force) {
        Map<String, Object> config = Config.getConfig();
        Object obsObj = config.get("agent_observability");
        Map<String, Object> cfg = obsObj instanceof Map
                ? (Map<String, Object>) obsObj : new LinkedHashMap<>();

        boolean evolutionRequested = Config.getSkillEvolutionEnabled(config);
        boolean trajectoryRequested = trajectoryUiEnabled(config);
        boolean wantEnabled = toBool(cfg.get("enabled"))
                || evolutionRequested
                || trajectoryRequested
                || force
                || forceEverEnabled;
        if (force) {
            forceEverEnabled = true;
        }

        if (!wantEnabled) {
            if (agentObservabilityActive) {
                shutdownAgentObservability();
            }
            return;
        }

        try {
            String tracesDir = getStringOr(cfg, "traces_dir", "");
            if (tracesDir.isEmpty()) {
                tracesDir = Paths.getUserWorkspaceDir().resolve(".trace").toString();
            }
            Map<String, Object> obsCfg = ObservabilityRuntime.buildObservabilityConfig(
                    cfg,
                    "jiuwenswarm-agent",
                    "otlp_grpc",
                    "http://localhost:4317",
                    tracesDir);
            boolean providerExisted = ObservabilityRuntime.acquireObservabilityDemand("agent",
                    obsCfg);
            boolean wasActive = agentObservabilityActive;
            agentObservabilityActive = true;
            if (!wasActive) {
                String exporter = getStringOr(cfg, "exporter", "otlp_grpc");
                if (providerExisted) {
                    LOG.info("[AgentObservability] reusing existing observability provider"
                            + " (owned by another subsystem)");
                } else {
                    LOG.info("[AgentObservability] enabled: exporter={} exporterTarget={}",
                            exporter, "file".equals(exporter) ? tracesDir
                                    : getStringOr(cfg, "endpoint", "http://localhost:4317"));
                }
            }
            syncTrajectoryRuntime(config);
        } catch (RuntimeException ex) {
            agentObservabilityActive = false;
            if (evolutionRequested) {
                throw new IllegalStateException("Agent evolution observability initialization"
                        + " failed", ex);
            }
            LOG.warn("[AgentObservability] init failed: {}", ex.getMessage());
        }
    }

    /**
     * Shutdown single-agent observability (on disable or process exit).
     */
    public static void shutdownAgentObservability() {
        if (!agentObservabilityActive) {
            return;
        }
        try {
            TrajectoryRuntime.shutdown();
            ObservabilityRuntime.releaseObservabilityDemand("agent");
            agentObservabilityActive = false;
            LOG.info("[AgentObservability] disabled");
        } catch (RuntimeException ex) {
            LOG.warn("[AgentObservability] shutdown failed: {}", ex.getMessage());
        }
    }

    /**
     * Stamp the synthetic team marker the observability rail keys off.
     *
     * @param agent the DeepAgent instance about to run; null is a no-op
     */
    public static void markSingleAgentTeam(Object agent) {
        if (agent == null) {
            return;
        }
        try {
            java.lang.reflect.Method getter = agent.getClass().getMethod("getTeamName");
            Object existing = getter.invoke(agent);
            if (existing != null && !existing.toString().isEmpty()) {
                return;
            }
            java.lang.reflect.Method setter = agent.getClass().getMethod("setTeamName",
                    String.class);
            setter.invoke(agent, SINGLE_AGENT_TEAM_NAME);
        } catch (NoSuchMethodException ex) {
            LOG.debug("[AgentObservability] set team_name on agent failed (no accessor): {}",
                    ex.getMessage());
        } catch (ReflectiveOperationException ex) {
            LOG.debug("[AgentObservability] set team_name on agent failed: {}", ex.getMessage());
        }
    }

    /**
     * Give a sub-agent its own agent-tier span for the run that dispatches it.
     *
     * @param subagent the freshly created sub-agent DeepAgent; null is a no-op
     */
    public static void attachSubagentObservability(Object subagent) {
        if (subagent == null) {
            return;
        }
        markSingleAgentTeam(subagent);
    }

    /**
     * Trace every sub-agent, whichever tool dispatched it.
     *
     * <p>Sub-agent tier spans are produced by the trajectory rail of the
     * owning agent; no extra hook install is required on this path.</p>
     */
    public static void installSubagentObservabilityHook() {
        LOG.debug("[AgentObservability] subagent spans produced by the trajectory rail");
    }

    /**
     * Open a run-root span around a single-agent request.
     *
     * @param sessionId session id owning the run
     * @param mode swarm agent mode ({@code work}, {@code code}, {@code team})
     * @param requestId stable request id, or null to derive one
     * @return handle for {@link #closeAgentRunSpan}, or null when
     *         observability is not active
     */
    public static RunSpanHandle openAgentRunSpan(String sessionId, String mode,
                                                 String requestId) {
        if (!agentObservabilityActive || !com.openjiuwen.extensions.trajectory.
                TrajectoryObservability.isAvailable()) {
            return null;
        }
        String sid = sessionId != null ? sessionId : "";
        try {
            TrajectoryStore.TurnAllocation turn = resolveTurn(sid);
            TrajectorySpanContext.RunInfo info = TrajectorySpanContext.RunInfo.builder()
                    .sessionId(sid)
                    .mode(mode != null ? mode : "work")
                    .requestId(requestId != null && !requestId.isBlank()
                            ? requestId : UUID.randomUUID().toString())
                    .runId(requestId != null && !requestId.isBlank()
                            ? requestId : UUID.randomUUID().toString())
                    .turnId(turn.turnId())
                    .turnNumber(turn.turnNumber())
                    .requestNumber(turn.requestNumber())
                    .subjectId(TrajectoryStore.SubjectIds.MAIN)
                    .subjectDisplayName("Assistant")
                    .subjectKind(TrajectoryStore.SubjectIds.MAIN_AGENT_KIND)
                    .subjectSessionId(sid)
                    .build();
            RunSpanHandle handle = new RunSpanHandle(RunSpans.open(info), sid);
            ROOT_SPANS.put(sid, handle);
            return handle;
        } catch (RuntimeException ex) {
            LOG.warn("[AgentObservability] open run span failed for session {}: {}",
                    sid, ex.getMessage());
            return null;
        }
    }

    /**
     * End the run-root span opened by {@link #openAgentRunSpan}.
     *
     * @param handle handle returned by {@link #openAgentRunSpan}, may be null
     * @param sessionId session id the span belongs to
     * @param output final assistant output, may be null
     */
    public static void closeAgentRunSpan(RunSpanHandle handle, String sessionId,
                                         String output) {
        closeAgentRunSpan(handle, sessionId, output, null);
    }

    /**
     * End the run-root span with a terminal error.
     *
     * @param handle handle returned by {@link #openAgentRunSpan}, may be null
     * @param sessionId session id the span belongs to
     * @param output final assistant output, may be null
     * @param error terminal error, may be null for normal completion
     */
    public static void closeAgentRunSpan(RunSpanHandle handle, String sessionId,
                                         String output, Throwable error) {
        String sid = sessionId != null ? sessionId : "";
        RunSpanHandle registered = ROOT_SPANS.get(sid);
        if (registered != null && (handle == null || registered == handle)) {
            ROOT_SPANS.remove(sid);
        }
        if (handle == null) {
            return;
        }
        try {
            if (error != null) {
                handle.runSpan.fail(error);
            } else {
                handle.runSpan.complete();
            }
        } catch (RuntimeException ex) {
            LOG.warn("[AgentObservability] close run span failed for session {}: {}",
                    sid, ex.getMessage());
        }
    }

    /**
     * Create a trajectory rail for a newly built agent.
     *
     * <p>Syncs observability first so an agent built by the very first request
     * still gets its rail: the runtime activates lazily on that request, which
     * would otherwise race the build and silently drop span production.</p>
     *
     * @return the rail, or null when trajectory observability cannot activate
     */
    public static com.openjiuwen.extensions.trajectory.TrajectoryRail createTrajectoryRail() {
        syncAgentObservability(false);
        if (!agentObservabilityActive
                || !com.openjiuwen.extensions.trajectory.TrajectoryObservability.isAvailable()) {
            return null;
        }
        return new com.openjiuwen.extensions.trajectory.TrajectoryRail(
                com.openjiuwen.extensions.trajectory.TrajectoryObservability.active()
                        .getTracer());
    }

    private static TrajectoryStore.TurnAllocation resolveTurn(String sessionId) {
        TrajectoryRuntime runtime = TrajectoryRuntime.active();
        if (runtime != null) {
            try {
                return runtime.nextTurn(sessionId);
            } catch (RuntimeException ex) {
                LOG.warn("[AgentObservability] turn allocation failed: {}", ex.getMessage());
            }
        }
        return new TrajectoryStore.TurnAllocation(UUID.randomUUID().toString(), 1L, 1L);
    }

    private static boolean trajectoryUiEnabled(Map<String, Object> config) {
        Object blockObj = config.get("trajectory_ui");
        if (!(blockObj instanceof Map)) {
            return false;
        }
        Object enabled = ((Map<?, ?>) blockObj).get("enabled");
        return toBool(enabled);
    }

    private static void syncTrajectoryRuntime(Map<String, Object> config) {
        TrajectorySettings settings = TrajectorySettings.fromConfig(
                config.get("trajectory_ui") instanceof Map
                        ? (Map<String, Object>) config.get("trajectory_ui") : null);
        TrajectoryRuntime.sync(settings);
    }

    /**
     * Handle owning one open run-root span.
     *
     * @since 0.2.5
     */
    public static final class RunSpanHandle {

        private final RunSpans.RunSpan runSpan;
        private final String sessionId;

        private RunSpanHandle(RunSpans.RunSpan runSpan, String sessionId) {
            this.runSpan = runSpan;
            this.sessionId = sessionId;
        }

        /**
         * The underlying run-root span handle.
         *
         * @return the run span
         */
        public RunSpans.RunSpan runSpan() {
            return runSpan;
        }

        /**
         * The session id the span belongs to.
         *
         * @return session id
         */
        public String sessionId() {
            return sessionId;
        }
    }

    private static String getStringOr(Map<String, Object> map, String key, String def) {
        if (map == null) {
            return def;
        }
        Object v = map.get(key);
        if (v == null) {
            return def;
        }
        String s = v.toString();
        return s.isEmpty() ? def : s;
    }

    private static boolean toBool(Object v) {
        if (v == null) {
            return false;
        }
        if (v instanceof Boolean) {
            return (Boolean) v;
        }
        return Boolean.parseBoolean(v.toString());
    }
}
