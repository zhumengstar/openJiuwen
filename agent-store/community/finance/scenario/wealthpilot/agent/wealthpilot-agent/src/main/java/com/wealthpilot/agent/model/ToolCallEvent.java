/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.model;

import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

/**
 * Tool call lifecycle event emitted by the agent runtime.
 * Mirrors the frontend {@code ToolEvent} shape: phase=start|end, name, args, preview.
 *
 * @since 0.1.0
 */
@Data
@SuperBuilder
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
public class ToolCallEvent extends AgentEvent {
    /**
     * "start" or "end"
     */
    private String phase;

    /**
     * Tool name, e.g. search_customers
     */
    private String name;

    /**
     * Raw tool arguments (parsed JSON object or string)
     */
    private Object args;

    /**
     * Short preview of the result (for phase=end)
     */
    private String preview;
}
