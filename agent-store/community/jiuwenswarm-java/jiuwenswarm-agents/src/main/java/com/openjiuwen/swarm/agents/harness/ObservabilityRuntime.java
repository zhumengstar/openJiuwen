/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness;

import com.openjiuwen.extensions.trajectory.SpanRecordProcessor;
import com.openjiuwen.extensions.trajectory.TrajectoryObservability;
import com.openjiuwen.extensions.trajectory.TrajectoryObservabilityConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Shared process-level observability and trajectory processor access.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.observability_runtime}.
 *
 * <p>Coordinates demand for the single global OpenTelemetry TracerProvider
 * between the agent and team runtimes. Only the coordinator that created the
 * provider owns its lifecycle; others reuse it silently. The provider is the
 * Agent Core trajectory observability runtime, whose span record processor
 * feeds the swarm trajectory store.</p>
 */
public final class ObservabilityRuntime {

    private static final Logger LOG = LoggerFactory.getLogger(ObservabilityRuntime.class);

    private static final Set<String> RUNTIMES = Collections.unmodifiableSet(
            new HashSet<>(java.util.Arrays.asList("agent", "team")));
    private static final Set<String> ACTIVE_RUNTIMES = ConcurrentHashMap.newKeySet();
    private static final ReentrantLock DEMAND_LOCK = new ReentrantLock();
    private static volatile boolean PROVIDER_OWNED = false;
    private static volatile SpanRecordProcessor TRAJECTORY_SPAN_PROCESSOR = null;

    private ObservabilityRuntime() {
    }

    /**
     * Return the trajectory processor shared by all JiuwenSwarm runtimes.
     *
     * <p>Non-null only after {@link #acquireObservabilityDemand} initialized
     * the trajectory observability runtime.</p>
     */
    public static Object getTrajectorySpanProcessor() {
        if (TRAJECTORY_SPAN_PROCESSOR != null) {
            return TRAJECTORY_SPAN_PROCESSOR;
        }
        DEMAND_LOCK.lock();
        try {
            if (TRAJECTORY_SPAN_PROCESSOR == null) {
                TRAJECTORY_SPAN_PROCESSOR = resolveCoreProcessor();
            }
            return TRAJECTORY_SPAN_PROCESSOR;
        } finally {
            DEMAND_LOCK.unlock();
        }
    }

    /**
     * Build the SDK config for one runtime without initializing the provider.
     *
     * <p>Returns a {@code Map} carrying the resolved config fields consumed by
     * {@link #acquireObservabilityDemand}.</p>
     */
    public static Map<String, Object> buildObservabilityConfig(
            Map<String, Object> config,
            String serviceName,
            String defaultExporter,
            String defaultEndpoint,
            String tracesDir) {
        java.util.LinkedHashMap<String, Object> cfg = new java.util.LinkedHashMap<>();
        cfg.put("enabled", true);
        cfg.put("service_name", getOrDefault(config, "service_name", serviceName));
        cfg.put("exporter", getOrDefault(config, "exporter", defaultExporter));
        cfg.put("endpoint", getOrDefault(config, "endpoint", defaultEndpoint));
        cfg.put("sample_rate", toDouble(getOrDefault(config, "sample_rate", 1.0)));
        cfg.put("attribute_value_max_length", toInt(getOrDefault(config,
                "attribute_value_max_length", 10240)));
        cfg.put("redact_prompts", toBool(getOrDefault(config, "redact_prompts", false)));
        cfg.put("redact_completions", toBool(getOrDefault(config, "redact_completions",
                false)));
        cfg.put("langfuse_public_key", getOrDefault(config, "langfuse_public_key", ""));
        cfg.put("langfuse_secret_key", getOrDefault(config, "langfuse_secret_key", ""));
        Object tracesDirCfg = config.get("traces_dir");
        cfg.put("traces_dir", tracesDirCfg != null && !tracesDirCfg.toString().isEmpty()
                ? tracesDirCfg.toString() : tracesDir);
        cfg.put("file_retention_days", toInt(getOrDefault(config, "file_retention_days", 7)));
        return cfg;
    }

    /**
     * Acquire one runtime's demand for the shared provider.
     *
     * <p>Initializes the Agent Core trajectory observability runtime on first
     * demand; later demands reuse it silently.</p>
     *
     * @param runtime requesting runtime name ({@code agent} or {@code team})
     * @param observabilityConfig resolved config map
     * @return true when the provider pre-existed
     */
    public static boolean acquireObservabilityDemand(String runtime,
                                                     Map<String, Object> observabilityConfig) {
        if (!RUNTIMES.contains(runtime)) {
            throw new IllegalArgumentException("unknown observability runtime: " + runtime);
        }
        DEMAND_LOCK.lock();
        try {
            boolean providerExisted = TrajectoryObservability.isAvailable();
            if (!providerExisted) {
                TrajectoryObservabilityConfig coreConfig = toCoreConfig(observabilityConfig);
                TrajectoryObservability.init(coreConfig);
                PROVIDER_OWNED = TrajectoryObservability.isAvailable();
                LOG.info("[ObservabilityRuntime] trajectory provider initialized for runtime"
                        + " {} (service={})", runtime,
                        coreConfig != null ? coreConfig.serviceName() : "n/a");
            }
            ACTIVE_RUNTIMES.add(runtime);
            return providerExisted;
        } finally {
            DEMAND_LOCK.unlock();
        }
    }

    /**
     * Release a runtime demand during process shutdown.
     */
    public static void releaseObservabilityDemand(String runtime) {
        if (!RUNTIMES.contains(runtime)) {
            throw new IllegalArgumentException("unknown observability runtime: " + runtime);
        }
        DEMAND_LOCK.lock();
        try {
            ACTIVE_RUNTIMES.remove(runtime);
            if (ACTIVE_RUNTIMES.isEmpty() && PROVIDER_OWNED) {
                TrajectoryObservability.shutdown();
                TRAJECTORY_SPAN_PROCESSOR = null;
                PROVIDER_OWNED = false;
                LOG.info("[ObservabilityRuntime] trajectory provider released");
            }
        } finally {
            DEMAND_LOCK.unlock();
        }
    }

    /**
     * Reset demand bookkeeping for isolated tests.
     */
    public static void resetObservabilityDemands() {
        DEMAND_LOCK.lock();
        try {
            ACTIVE_RUNTIMES.clear();
            PROVIDER_OWNED = false;
        } finally {
            DEMAND_LOCK.unlock();
        }
    }

    private static SpanRecordProcessor resolveCoreProcessor() {
        if (!TrajectoryObservability.isAvailable()) {
            LOG.debug("[ObservabilityRuntime] trajectory observability not yet acquired");
            return null;
        }
        return TrajectoryObservability.active().getSpanRecordProcessor();
    }

    private static TrajectoryObservabilityConfig toCoreConfig(
            Map<String, Object> observabilityConfig) {
        if (observabilityConfig == null) {
            return TrajectoryObservabilityConfig.disabled();
        }
        boolean enabled = toBool(observabilityConfig.get("enabled"));
        String serviceName = String.valueOf(observabilityConfig.getOrDefault("service_name",
                TrajectoryObservabilityConfig.DEFAULT_SERVICE_NAME));
        double sampleRate = toDouble(observabilityConfig.getOrDefault("sample_rate",
                TrajectoryObservabilityConfig.DEFAULT_SAMPLE_RATE));
        return new TrajectoryObservabilityConfig(enabled, serviceName, sampleRate);
    }

    private static Object getOrDefault(Map<String, Object> map, String key, Object def) {
        if (map == null) {
            return def;
        }
        Object v = map.get(key);
        return v == null ? def : v;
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

    private static int toInt(Object v) {
        if (v == null) {
            return 0;
        }
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        try {
            return Integer.parseInt(v.toString());
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private static double toDouble(Object v) {
        if (v == null) {
            return 0.0;
        }
        if (v instanceof Number) {
            return ((Number) v).doubleValue();
        }
        try {
            return Double.parseDouble(v.toString());
        } catch (NumberFormatException ex) {
            return 0.0;
        }
    }
}
