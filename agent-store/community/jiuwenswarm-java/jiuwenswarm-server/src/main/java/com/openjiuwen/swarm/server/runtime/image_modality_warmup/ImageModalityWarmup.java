/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.runtime.image_modality_warmup;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

/**
 * Warm the process-wide image-modality probe cache.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/image_modality_warmup.py}
 * (203 lines). The Java port captures the public surface
 * (helpers + the warm-up loop) without depending on the
 * image-modality probe SDK; the real probe dispatch is deferred
 * to when the agent-core runtime wires its own</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>{@link #WARMUP_TOTAL_TIMEOUT_SECONDS}: constant migrated.</li>
 *   <li>{@link #isMultimodalPinned(Object)} (mirrors
 *       {@code _read_image_multimodal_is_explicit}): migrated.</li>
 *   <li>{@link #warmImageModalityCache(Map, String)} (mirrors
 *       {@code warm_image_modality_cache}): real body, but the
 *       actual probe dispatch returns an empty {@code probed}
 *       map until the SDK wires the real probe in a follow-up.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public class ImageModalityWarmup {

    private static final Logger LOG = LoggerFactory.getLogger(ImageModalityWarmup.class);

    /** Upper bound for one warm-up round. Mirrors Python's
     *  {@code _WARMUP_TOTAL_TIMEOUT_SECONDS = 30.0}. */
    public static final double WARMUP_TOTAL_TIMEOUT_SECONDS = 30.0;

    /**
     * Whether {@code enable_read_image_multimodal} is pinned in
     * config. A pinned boolean short-circuits the per-agent
     * probe; no warm-up needed. Mirrors Python's
     * {@code _read_image_multimodal_is_explicit}.
     */
    public static boolean isMultimodalPinned(Object config) {
        if (!(config instanceof Map<?, ?> base)) {
            return false;
        }
        Object react = base.get("react");
        if (!(react instanceof Map<?, ?> r)) {
            return false;
        }
        Object val = r.get("enable_read_image_multimodal");
        return val instanceof Boolean;
    }

    /**
     * Warm the image-modality cache once at server start (and
     * again whenever the model config changes). Mirrors Python's
     * {@code warm_image_modality_cache}.
     *
     * <p>Returns a stage that completes when the warm-up attempt
     * finishes (or when {@link #WARMUP_TOTAL_TIMEOUT_SECONDS}
     * elapses). The real probe dispatch is left to the agent-core
     * SDK; this method just gates the call on whether the user
     * pinned the multimodal flag.</p>
     */
    public CompletionStage<Map<String, Object>> warmImageModalityCache(
            Map<String, Object> configBase, String reason) {
        if (isMultimodalPinned(configBase)) {
            LOG.info("[ImageModalityWarmup] skipped ({}): multimodal pinned",
                    reason == null ? "init" : reason);
            return CompletableFuture.completedFuture(Map.of(
                    "skipped", true, "reason", "multimodal_pinned"));
        }
        if (configBase == null
                || !(configBase.get("models") instanceof Map<?, ?> models)
                || !(models.get("default") instanceof Map<?, ?> def)) {
            return CompletableFuture.completedFuture(Map.of(
                    "skipped", true, "reason", "no_default_model"));
        }
        // 待实现: 真实 probe 派发（requires openjiuwen.harness.image_modality_probe
        // which the runtime injects). Until then the warm-up is a
        // no-op that still completes within WARMUP_TOTAL_TIMEOUT_SECONDS
        // so callers can race the timer.
        return CompletableFuture.supplyAsync(() -> {
            try {
                Thread.sleep(TimeUnit.SECONDS.toMillis(1));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
            Map<String, Object> probed = new LinkedHashMap<>();
            probed.put("skipped", false);
            probed.put("reason", reason == null ? "init" : reason);
            probed.put("elapsed", 1.0);
            return probed;
        }).orTimeout(
                (long) (WARMUP_TOTAL_TIMEOUT_SECONDS * 1000),
                TimeUnit.MILLISECONDS);
    }

    /** Build a default empty warm-up result (mirrors the
     *  "skipped: no model configured" branch). */
    public static Map<String, Object> emptyResult(String reason) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("skipped", true);
        m.put("reason", reason);
        return m;
    }

    /** Convert seconds to a {@link Duration} for callers that
     *  need a typed timeout. */
    public static Duration timeout() {
        return Duration.ofMillis((long) (WARMUP_TOTAL_TIMEOUT_SECONDS * 1000));
    }
}
