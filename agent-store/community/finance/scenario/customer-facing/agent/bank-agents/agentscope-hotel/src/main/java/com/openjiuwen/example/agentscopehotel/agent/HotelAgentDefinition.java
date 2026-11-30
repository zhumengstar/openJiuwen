/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.agentscopehotel.agent;

import com.openjiuwen.example.agentscopehotel.agent.mock.MockHotelInventory;
import com.openjiuwen.example.agentscopehotel.agent.tool.HotelTools;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.model.Model;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.tool.Toolkit;

import java.util.Objects;

/**
 * Builds the AgentScope {@link ReActAgent} that backs this demo. Pure Java, no Spring —
 * lives in {@code agent/} per openJiuwen convention. The Spring layer only calls
 * {@link #build(Model, MockHotelInventory)} to obtain a ready-to-run agent.
 *
 * <p>Registers the three hotel tools ({@code hotel_search}, {@code hotel_detail},
 * {@code book_hotel}) and attaches an {@code addAskRule("book_hotel", ...)} permission
 * so AgentScope emits {@code RequireUserConfirmEvent} before {@code book_hotel} executes —
 * the openJiuwen AgentScope adapter surfaces that event as
 * {@code TYPE_INTERRUPT kind=confirmation} on the A2A wire.
 *
 * @since 2026-08-25
 */
public final class HotelAgentDefinition {
    private static final String AGENT_NAME = "agentscope-hotel-react-agent";
    private static final String HOTEL_SEARCH_TOOL = "hotel_search";
    private static final String HOTEL_DETAIL_TOOL = "hotel_detail";
    private static final String BOOK_HOTEL_TOOL = "book_hotel";
    private static final String ALLOW_POLICY_ID = "hotel-readonly-allow";
    private static final String POLICY_ID = "hotel-booking-approval";

    private HotelAgentDefinition() {
    }

    /**
     * Constructs the ReActAgent with hotel tools + booking permission rule.
     *
     * @param model     configured LLM model (typically {@code OpenAIChatModel})
     * @param inventory shared hotel inventory instance
     * @return a fully wired AgentScope {@link ReActAgent}
     */
    public static ReActAgent build(Model model, MockHotelInventory inventory) {
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(inventory, "inventory");

        Toolkit toolkit = new Toolkit();
        toolkit.registerTool(new HotelTools(inventory));

        return ReActAgent.builder()
            .name(AGENT_NAME)
            .sysPrompt(HotelSystemPrompt.TEXT)
            .model(model)
            .toolkit(toolkit)
            .permissionContext(askBeforeBooking())
            .build();
    }

    /**
     * Configures per-tool AgentScope permission rules for the hotel scenario.
     *
     * <p>AgentScope 2.0's {@link PermissionMode} defaults are traps for the naive user:
     * {@code DEFAULT} means "ask user for anything without a rule", while {@code DONT_ASK}
     * means "silently DENY anything without a rule" (not "silently allow"). To avoid
     * depending on either fallback we attach an explicit rule to <em>every</em> tool:
     * <ul>
     *   <li>{@code hotel_search} / {@code hotel_detail} — pure reads, {@code ALLOW}</li>
     *   <li>{@code book_hotel} — mutation, {@code ASK} so AgentScope raises
     *       {@code RequireUserConfirmEvent} and the openJiuwen AgentScope adapter
     *       surfaces it as {@code TYPE_INTERRUPT kind=confirmation} on the A2A wire.</li>
     * </ul>
     *
     * <p>The chosen {@code mode(PermissionMode.DEFAULT)} is only a defensive fallback for
     * any tool we later add without an explicit rule (it will ASK, which is safer than a
     * silent DENY).
     *
     * @return the permission context state to hand to the ReActAgent builder
     */
    private static PermissionContextState askBeforeBooking() {
        return PermissionContextState.builder()
            .mode(PermissionMode.DEFAULT)
            .addAllowRule(HOTEL_SEARCH_TOOL, new PermissionRule(
                HOTEL_SEARCH_TOOL, null, PermissionBehavior.ALLOW, ALLOW_POLICY_ID))
            .addAllowRule(HOTEL_DETAIL_TOOL, new PermissionRule(
                HOTEL_DETAIL_TOOL, null, PermissionBehavior.ALLOW, ALLOW_POLICY_ID))
            .addAskRule(BOOK_HOTEL_TOOL, new PermissionRule(
                BOOK_HOTEL_TOOL, null, PermissionBehavior.ASK, POLICY_ID))
            .build();
    }
}
