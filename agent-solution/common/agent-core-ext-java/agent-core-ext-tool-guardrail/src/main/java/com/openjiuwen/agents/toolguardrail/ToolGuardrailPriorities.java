/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail;

/**
 * Rail priority constants for the tool safety guardrail chain.
 *
 * <p>agent-core fires rail callbacks in descending priority order and defaults every rail to
 * {@code 50}, which places the guardrail behind business rails such as task planning ({@code 90})
 * and event emission ({@code 80}). The guardrail must observe a tool call before any business rail
 * can rewrite it, so the host elevates the whole chain above the reserved floor.</p>
 *
 * <p>This class is the single definition of those values, and doubles as the coordination table for
 * the shared priority scale. Numbers must never be restated elsewhere — restated copies drift.</p>
 *
 * <table border="1">
 *   <caption>rails on the shared scale, descending execution order</caption>
 *   <tr><th>Rail</th><th>Priority</th><th>Owner</th></tr>
 *   <tr><td>{@code AllowedToolsGateRail}</td><td>{@link #ALLOWED_TOOLS_GATE} (200)</td><td>this module</td></tr>
 *   <tr><td>{@code GuardrailPermissionRail}</td><td>{@link #PERMISSION_INTERRUPT} (190)</td><td>this module</td></tr>
 *   <tr><td>{@code GuardrailDecisionObserverRail}</td><td>{@link #DECISION_OBSERVER} (185)</td>
 *       <td>this module</td></tr>
 *   <tr><td>── reserved floor ──</td><td>{@link #RESERVED_FLOOR} (150)</td><td>no rail may sit here or above</td></tr>
 *   <tr><td>{@code CancelRail}</td><td>100</td><td>EDPAgent</td></tr>
 *   <tr><td>{@code TaskPlanningRail}</td><td>90</td><td>EDPAgent</td></tr>
 *   <tr><td>{@code EdpaEventRail}</td><td>80</td><td>EDPAgent</td></tr>
 *   <tr><td>{@code PreCompletionChecklistRail}</td><td>80</td><td>react-rails</td></tr>
 *   <tr><td>default tier</td><td>50</td><td>agent-core default for any rail that does not set one</td></tr>
 * </table>
 *
 * <p>The guardrail must sit above every business rail because those rails may rewrite the tool name
 * and arguments; a guardrail running after them would judge something other than what the model
 * actually asked for.</p>
 *
 * @since 0.1.1
 */
public final class ToolGuardrailPriorities {
    /** Allowed-tools short-circuit rail: runs first so unlisted tools never reach the engine. */
    public static final int ALLOWED_TOOLS_GATE = 200;

    /** agent-core permission interrupt rail, elevated by the host from its {@code 90} default. */
    public static final int PERMISSION_INTERRUPT = 190;

    /** Read-only decision observer, immediately after the permission rail. */
    public static final int DECISION_OBSERVER = 185;

    /** Floor reserved for the guardrail chain; business rails must stay below it. */
    public static final int RESERVED_FLOOR = 150;

    private ToolGuardrailPriorities() {
    }
}
