/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.channel;

import com.openjiuwen.edp.config.EdpConfig;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;

/**
 * ToolDataChannel 四元组隔离键工厂。
 *
 * @since 2024-01-01
 *
 */

public final class ToolDataKeyFactory {
    private static final String DEFAULT_TENANT_ID = "defaultTenant";
    private static final String DEFAULT_CONTEXT_ID = "defaultContext";
    private static final String DEFAULT_TASK_ID = "defaultTask";

    private ToolDataKeyFactory() {
    }

    /**
     * Creates a key from the callback context.
     *
     * @param ctx the ctx value
     * @param edpConfig the edpConfig value
     * @param defaultAgentId the defaultAgentId value
     * @return the result
     */
    public static ToolDataKey fromContext(AgentCallbackContext ctx, EdpConfig edpConfig, String defaultAgentId) {
        String tenantId = resolveFromExtra(ctx, "tenantId", "tenant_id");
        String agentId = resolveFromExtra(ctx, "agentId", "agent_id");
        String contextId = resolveFromExtra(ctx, "contextId", "context_id");
        String taskId = resolveFromExtra(ctx, "taskId", "task_id");

        if (isBlank(contextId) && ctx != null && ctx.getSession() != null) {
            contextId = ctx.getSession().getSessionId();
        }
        if (isBlank(taskId)) {
            taskId = contextId;
        }

        return new ToolDataKey(nonBlank(tenantId, DEFAULT_TENANT_ID), nonBlank(agentId, defaultAgentId),
                nonBlank(contextId, DEFAULT_CONTEXT_ID), nonBlank(taskId, DEFAULT_TASK_ID));
    }

    private static String resolveFromExtra(AgentCallbackContext ctx, String camelKey, String snakeKey) {
        if (ctx == null || ctx.getExtra() == null) {
            return "";
        }
        Object value = ctx.getExtra().get(camelKey);
        if (value == null) {
            value = ctx.getExtra().get(snakeKey);
        }
        return value != null ? String.valueOf(value) : "";
    }

    private static String nonBlank(String value, String fallback) {
        return isBlank(value) ? fallback : value;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
