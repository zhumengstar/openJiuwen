/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.swarm.providers;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * No-factory class-rail declarations for swarm-owned team rails.
 *
 * <p>Java translation of {@code jiuwenswarm/agents/swarm/providers/builtin_rails.py}.
 *
 * <p>Risk 9: the Python module uses openjiuwen's {@code @harness_element}
 * decorator and manifest catalog APIs which do NOT exist in agent-core-java
 * yet. Provider name constants are preserved; factory functions are stubbed.
 */
public final class BuiltinRails {

    private static final Logger log = LoggerFactory.getLogger(BuiltinRails.class);

    private BuiltinRails() {
    }

    /** No-parameter swarm-owned rail type names; namespaced under "swarm.". */
    public static final String RESPONSE_PROMPT = "swarm.response_prompt";
    public static final String STREAM_EVENT = "swarm.stream_event";
    public static final String AVATAR_PROMPT = "swarm.avatar_prompt";
    public static final String MULTIMODAL_IMAGE = "swarm.multimodal_image";

    /**
     * Build the response-format prompt rail.
     *
     * <p>Risk 9: stubbed — the manifest registration mechanism is not yet
     * available in agent-core-java.
     *
     * @param params  provider params (unused)
     * @param context build context (used to read channel)
     * @return the rail instance, or null when stubbed
     */
    public static Object buildResponsePromptRail(java.util.Map<String, Object> params, Object context) {
        // TODO Risk 9: @harness_element decorator + ConstructionInput not available in agent-core-java
        log.warn("[swarm.builtin_rails] buildResponsePromptRail stubbed (risk 9): {}", RESPONSE_PROMPT);
        return null;
    }

    /**
     * Build the JiuSwarm stream event rail.
     *
     * <p>Risk 9: stubbed.
     */
    public static Object buildStreamEventRail() {
        log.warn("[swarm.builtin_rails] buildStreamEventRail stubbed (risk 9): {}", STREAM_EVENT);
        return null;
    }

    /**
     * Build the avatar prompt rail.
     *
     * <p>Risk 9: stubbed.
     */
    public static Object buildAvatarPromptRail() {
        log.warn("[swarm.builtin_rails] buildAvatarPromptRail stubbed (risk 9): {}", AVATAR_PROMPT);
        return null;
    }

    /**
     * Build the multimodal image rail.
     *
     * <p>Risk 9: stubbed.
     */
    public static Object buildMultimodalImageRail() {
        log.warn("[swarm.builtin_rails] buildMultimodalImageRail stubbed (risk 9): {}", MULTIMODAL_IMAGE);
        return null;
    }
}
