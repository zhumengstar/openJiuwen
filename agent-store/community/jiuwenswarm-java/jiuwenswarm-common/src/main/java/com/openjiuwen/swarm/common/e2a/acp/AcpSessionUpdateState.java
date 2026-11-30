/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.e2a.acp;

import java.util.Map;

/**
 * Mutable state tracking for ACP session-update emission.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.e2a.acp.session_updates.AcpSessionUpdateState} {@code Protocol}.
 * Implementations (typically a plain POJO) hold the assistant/thought message ids, accumulated text and a per-
 * tool-call cache; the builders in {@link AcpSessionUpdates} mutate this state.
 *
 * @since 0.2.0
 */
public interface AcpSessionUpdateState {

    /**
     * @return the assistant message id (nullable)
     */
    String getAssistantMessageId();

    /**
     * @param id the assistant message id
     */
    void setAssistantMessageId(String id);

    /**
     * @return accumulated assistant text (nullable)
     */
    String getAssistantText();

    /**
     * @param text accumulated assistant text
     */
    void setAssistantText(String text);

    /**
     * @return the thought message id (nullable)
     */
    String getThoughtMessageId();

    /**
     * @param id the thought message id
     */
    void setThoughtMessageId(String id);

    /**
     * @return accumulated thought text (nullable)
     */
    String getThoughtText();

    /**
     * @param text accumulated thought text
     */
    void setThoughtText(String text);

    /**
     * @return the user message id (nullable)
     */
    String getUserMessageId();

    /**
     * @return the per-tool-call cache (nullable; builders lazily allocate)
     */
    Map<String, Map<String, Object>> getToolCallCache();

    /**
     * @param cache the per-tool-call cache
     */
    void setToolCallCache(Map<String, Map<String, Object>> cache);
}
