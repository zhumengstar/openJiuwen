/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.model;

import lombok.Builder;
import lombok.Data;
import java.util.List;
import java.util.Map;

/**
 * ChatRequest.
 *
 * @since 0.1.0
 */
@Data
@Builder
public class ChatRequest {
    private String sessionId;
    private String message;
    private List<MessageHistory> history;
    private Map<String, Object> context;

    /**
     * MessageHistory.
     *
     * @since 0.1.0
     */
    @Data
    @Builder
    public static class MessageHistory {
        private String role;
        private String content;
    }
}
