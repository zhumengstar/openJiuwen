/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail;

import com.openjiuwen.agents.toolguardrail.config.ToolGuardrailConfig;
import com.openjiuwen.agents.toolguardrail.interrupt.PermissionAskInterruptMapper;
import com.openjiuwen.agents.toolguardrail.rail.AllowedToolsGateRail;
import com.openjiuwen.agents.toolguardrail.rail.GuardrailDecisionObserverRail;
import com.openjiuwen.agents.toolguardrail.rail.GuardrailPermissionRail;
import com.openjiuwen.agents.toolguardrail.rail.PermissionEngineEnricher;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.security.PermissionInterruptRail;
import com.openjiuwen.harness.security.PermissionEngine;
import com.openjiuwen.harness.security.PermissionResult;
import com.openjiuwen.harness.security.ToolPermissionHost;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.Objects;

/**
 * The one call that installs the tool guardrail onto an agent.
 *
 * <p>Everything that must be identical across hosts happens here: rail construction, registration,
 * priorities and the wiring assertion. A host supplies a permission snapshot and a few injections
 * and never needs to know that priority numbers exist.</p>
 *
 * <p>The guardrail is a fail-closed capability, so this method never degrades: any misuse or failed
 * assertion throws. A deployment that looks installed but is not enforcing is worse than one that
 * refuses to start.</p>
 *
 * <p><b>The host must not put the permission snapshot into {@code DeepAgentConfig}.</b> The
 * permission rail is constructed here; leaving it in the config makes the agent register a second,
 * un-enriched rail alongside this one. That misuse is detected and rejected rather than left to
 * surface later on the confirmation branch only.</p>
 *
 * @since 0.1.1
 */
public final class ToolGuardrail {
    private static final Logger LOGGER = LoggerFactory.getLogger(ToolGuardrail.class);

    private ToolGuardrail() {
    }

    /**
     * Installs the guardrail rail chain onto an agent.
     *
     * @param agent target agent; the rails are registered on its inner base agent
     * @param options snapshot and host injections
     * @throws IllegalStateException on misuse: an existing permission rail, a snapshot that does
     *         not declare the engine enabled, or a wiring assertion that fails
     * @since 0.1.1
     */
    public static void install(DeepAgent agent, ToolGuardrailOptions options) {
        Objects.requireNonNull(agent, "agent");
        Objects.requireNonNull(options, "options");
        ToolGuardrailConfig config = options.config();
        if (!config.enabled()) {
            throw new IllegalStateException("Refusing to install the tool guardrail: the configuration does not"
                    + " declare enabled=true. A host that does not want the guardrail should not call install().");
        }
        if (alreadyInstalled(agent)) {
            return;
        }
        rejectForeignPermissionRail(agent);
        Map<String, Object> snapshot = options.permissionsSnapshot();

        // Same inputs agent-core's own registration would have passed (snapshot, workspace root, no
        // extra checkers). The rail itself cannot come from core's factory because that returns the
        // base rail and this chain needs the confirmation-shaping subclass.
        PermissionEngine engine = new PermissionEngine(snapshot, null, null, workspaceRootOf(agent).orElse(null));
        ToolPermissionHost host = new ToolPermissionHost();
        host.setPermissionsSnapshotSupplier(() -> snapshot);
        host.setWorkspaceDirResolver(() -> workspaceRootOf(agent).orElse(null));
        PermissionAskInterruptMapper mapper = new PermissionAskInterruptMapper(engine, options.auditListener(),
                options.riskHintResolver());

        List<AgentRail> rails = new ArrayList<>(3);
        rails.add(new AllowedToolsGateRail(() -> snapshot, options.auditListener()));
        rails.add(new GuardrailPermissionRail(engine, host, mapper));
        rails.add(new GuardrailDecisionObserverRail(options.auditListener(),
                enricherFor(engine, options).orElse(null)));

        for (AgentRail rail : rails) {
            agent.getAgent().registerRail(rail);
            agent.getRegisteredRails().add(rail);
        }
        assertWiring(agent, rails);
        LOGGER.info("Tool guardrail installed: gate={}, permissionInterrupt={}, observer={}, allowedTools={}",
                ToolGuardrailPriorities.ALLOWED_TOOLS_GATE, ToolGuardrailPriorities.PERMISSION_INTERRUPT,
                ToolGuardrailPriorities.DECISION_OBSERVER, snapshot.get(AllowedToolsGateRail.ALLOWED_TOOLS_KEY));
    }

    /**
     * Reports whether this module has already installed the chain on this agent.
     *
     * <p>Hosts hang installation off a hook that runs before every execution, so a resumed
     * interrupt re-enters it by construction. Repeating the install must be a silent no-op rather
     * than an error: the alternative is asking every host to track installation itself, which is
     * the same weak-map in every host.</p>
     *
     * @param agent target agent
     * @return true when our own permission rail is already registered
     * @since 0.1.2
     */
    private static boolean alreadyInstalled(DeepAgent agent) {
        for (Object rail : agent.getRegisteredRails()) {
            if (rail instanceof GuardrailPermissionRail) {
                return true;
            }
        }
        return false;
    }

    /**
     * Rejects an agent that carries a permission rail this module did not construct.
     *
     * <p>The only way that happens is the host also passing permissions through the agent config,
     * which would leave two rails judging the same call and only one of them shaping confirmation
     * interrupts correctly. This is misuse, not a repeat install, so it throws.</p>
     *
     * @param agent target agent
     * @since 0.1.1
     */
    private static void rejectForeignPermissionRail(DeepAgent agent) {
        for (Object rail : agent.getRegisteredRails()) {
            if (rail instanceof PermissionInterruptRail) {
                throw new IllegalStateException("A permission interrupt rail this module did not construct is already"
                        + " registered on this agent. Remove 'permissions' from DeepAgentConfig: the tool guardrail"
                        + " constructs the rail itself, and two of them would judge every tool call twice.");
            }
        }
    }

    /**
     * Resolves the workspace root the permission engine projects paths against.
     *
     * <p>Must match what the agent's own registration would have passed, otherwise file-guard path
     * rules resolve against a different base and silently stop matching.</p>
     *
     * @param agent target agent
     * @return workspace root, empty when the agent exposes none
     * @since 0.1.1
     */
    private static Optional<Path> workspaceRootOf(DeepAgent agent) {
        return agent.getWorkspace() == null ? Optional.empty() : Optional.ofNullable(agent.getWorkspace().root());
    }

    private static Optional<PermissionEngineEnricher> enricherFor(PermissionEngine engine,
            ToolGuardrailOptions options) {
        if (!options.enrichAllowDecisions()) {
            return Optional.empty();
        }
        return Optional.of((toolName, toolArgs) -> {
            PermissionResult result = engine.checkPermission(toolName, asArgs(toolArgs));
            return result.getMatchedRule() == null ? "" : result.getMatchedRule();
        });
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asArgs(Object toolArgs) {
        return toolArgs instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static void assertWiring(DeepAgent agent, List<AgentRail> rails) {
        for (AgentRail rail : rails) {
            if (rail.getPriority() < ToolGuardrailPriorities.RESERVED_FLOOR) {
                throw new IllegalStateException("Guardrail rail " + rail.getClass().getSimpleName() + " has priority "
                        + rail.getPriority() + ", below the reserved floor " + ToolGuardrailPriorities.RESERVED_FLOOR
                        + "; business rails would run before the guardrail sees the call");
            }
        }
        if (rails.size() != 3) {
            throw new IllegalStateException("Guardrail wiring incomplete: expected 3 rails but registered "
                    + rails.size());
        }
        assertReservedBandIsOurs(agent, rails);
    }

    /**
     * Fails when a rail this module did not register sits in the guardrail's reserved band.
     *
     * <p>The band above {@link ToolGuardrailPriorities#RESERVED_FLOOR} is a cross-module convention,
     * and a convention nobody checks is a convention that drifts. A foreign rail up there runs
     * before or between the guardrail rails and can rewrite, skip or answer the call the guardrail
     * is about to judge, so the guardrail would be judging something other than what executes.</p>
     *
     * <p>This closes the band at install time only. A rail registered later — by the host, or by
     * {@code DeepAgent} completing its own initialization after this call — is not visible here;
     * hosts must install the guardrail after the agent's own rails are in place.</p>
     *
     * @param agent target agent
     * @param ours the rails this installation registered
     * @since 0.1.1
     */
    private static void assertReservedBandIsOurs(DeepAgent agent, List<AgentRail> ours) {
        for (Object registered : agent.getRegisteredRails()) {
            if (!(registered instanceof AgentRail rail) || ours.contains(rail)) {
                continue;
            }
            if (rail.getPriority() >= ToolGuardrailPriorities.RESERVED_FLOOR) {
                throw new IllegalStateException("Rail " + rail.getClass().getSimpleName() + " occupies priority "
                        + rail.getPriority() + ", inside the guardrail's reserved band (>= "
                        + ToolGuardrailPriorities.RESERVED_FLOOR + "). Move it below the floor: a rail in this band"
                        + " runs alongside the guardrail and can change the call the guardrail already judged.");
            }
        }
    }
}
