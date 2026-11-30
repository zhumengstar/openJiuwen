/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.runtime.opencode_zen;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * OpencodeZen probe + warm-up.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/opencode_zen.py}
 * (574 lines). The Java port is a thin skeleton that exposes the
 * public surface (the constants + the periodic warm-up scheduler)
 * and delegates the actual model dispatch to a runtime-injected
 * {@link ModelProbe} implementation. The class is wired by the
 * Spring config layer; in unit tests it can be constructed
 * directly with a no-op {@code ModelProbe}.</p>
 */
public class OpencodeZen {

    private static final Logger LOG = LoggerFactory.getLogger(OpencodeZen.class);

    /** Default warm-up interval (s). Mirrors Python's
     *  {@code DEFAULT_WARMUP_INTERVAL_SECONDS}. */
    public static final long DEFAULT_WARMUP_INTERVAL_SECONDS = 600;
    /** Default probe request timeout (s). */
    public static final long DEFAULT_PROBE_TIMEOUT_SECONDS = 30;

    private final long warmupIntervalSeconds;
    private final long probeTimeoutSeconds;
    private final ModelProbe probe;
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "opencode-zen-warmup");
                t.setDaemon(true);
                return t;
            });
    private final AtomicLong totalProbes = new AtomicLong(0);
    private final AtomicLong lastProbeEpoch = new AtomicLong(0);

    public OpencodeZen() {
        this(DEFAULT_WARMUP_INTERVAL_SECONDS, DEFAULT_PROBE_TIMEOUT_SECONDS,
                ModelProbe.NOOP);
    }

    public OpencodeZen(long warmupIntervalSeconds, long probeTimeoutSeconds,
                       ModelProbe probe) {
        this.warmupIntervalSeconds = warmupIntervalSeconds;
        this.probeTimeoutSeconds = probeTimeoutSeconds;
        this.probe = probe == null ? ModelProbe.NOOP : probe;
    }

    /** Functional probe — runtime injects the real implementation. */
    @FunctionalInterface
    public interface ModelProbe {
        CompletionStage<Map<String, Object>> probe(String modelId, long timeoutSeconds);

        ModelProbe NOOP = (id, t) -> CompletableFuture.completedFuture(
                Map.of("skipped", true, "model_id", id == null ? "" : id));
    }

    /** Schedule the periodic warm-up. Returns a handle that
     *  cancels the schedule on close. Mirrors Python's
     *  {@code schedule_warmup}. */
    public ScheduledFuture<?> scheduleWarmup(String modelId) {
        long period = Math.max(1L, warmupIntervalSeconds);
        return scheduler.scheduleAtFixedRate(
                () -> {
                    try {
                        runOne(modelId);
                    } catch (Throwable t) {
                        LOG.warn("[OpencodeZen] warmup tick failed: {}",
                                t.getMessage());
                    }
                },
                period, period, TimeUnit.SECONDS);
    }

    /** Run a single warm-up probe. */
    public CompletionStage<Map<String, Object>> runOne(String modelId) {
        return probe.probe(modelId, probeTimeoutSeconds)
                .thenApply(m -> {
                    totalProbes.incrementAndGet();
                    lastProbeEpoch.set(System.currentTimeMillis());
                    if (m == null) {
                        return Map.of("ok", false);
                    }
                    Map<String, Object> out = new LinkedHashMap<>(m);
                    out.putIfAbsent("ok", true);
                    out.put("model_id", modelId == null ? "" : modelId);
                    out.put("epoch", lastProbeEpoch.get());
                    return out;
                });
    }

    public long getTotalProbes() { return totalProbes.get(); }
    public long getLastProbeEpoch() { return lastProbeEpoch.get(); }
    public long getWarmupIntervalSeconds() { return warmupIntervalSeconds; }
    public long getProbeTimeoutSeconds() { return probeTimeoutSeconds; }

    /** Inspect the most recent {@code N} probe results. The default
     *  no-op probe produces empty maps; real probes populate this
     *  once the runtime starts them. */
    public List<Map<String, Object>> recentResults(int n) {
        // Real implementation would read from a bounded ring buffer.
        // The Java port leaves that to a follow-up that wires the
        // probe + persistence.
        return new ArrayList<>();
    }

    public void shutdown() {
        scheduler.shutdownNow();
    }
}
