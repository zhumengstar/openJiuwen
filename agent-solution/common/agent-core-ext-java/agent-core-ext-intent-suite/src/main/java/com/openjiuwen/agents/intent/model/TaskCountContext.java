/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.model;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable business-message projection supplied to the task-count SPI.
 *
 * @param query current user semantic to classify
 * @param messages bounded user and assistant business messages
 * @param conversationId conversation correlation identifier
 * @param attributes allowlisted non-sensitive string attributes
 *
 * @since 0.1.1
 */
public record TaskCountContext(String query, List<ProjectedMessage> messages, String conversationId,
        Map<String, String> attributes) {
    public TaskCountContext {
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(messages, "messages");
        Objects.requireNonNull(conversationId, "conversationId");
        Objects.requireNonNull(attributes, "attributes");
        messages = List.copyOf(messages);
        attributes = Map.copyOf(attributes);
    }
}
