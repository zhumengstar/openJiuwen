/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.external;

import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.a2a.catalog.RemoteAgentEntry;

import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentSkill;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Installs remote A2A tool rails into supported AgentCore agents and keeps
 * them in sync with the remote catalog (FEAT-062 L2 catalog change
 * propagation): every {@link #install} compares the desired tool specs with
 * the installed state, re-registers the rail when the catalog added or
 * updated an agent, and unregisters it when the catalog removed every
 * remote agent. Local tools and rails owned by other installers are never
 * touched, and a failed replacement rolls back to the previous rail so the
 * next call can retry.
 *
 * @since 2026-06-30
 */
public class RemoteA2aToolInstaller {
    private static final Logger log = LoggerFactory.getLogger(RemoteA2aToolInstaller.class);
    private static final Map<String, Object> INPUT_SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of(
                    "remoteInput", Map.of(
                            "type", "string",
                            "description", "Text to send as the remote A2A user message.")),
            "required", List.of("remoteInput"),
            "additionalProperties", true);

    private final A2ARemoteAgentCardRegistry registry;

    private final Map<Object, Installed> installed = Collections.synchronizedMap(new WeakHashMap<>());

    private RemoteA2aToolInstaller(A2ARemoteAgentCardRegistry registry) {
        this.registry = registry;
    }

    /**
     * Creates a remote A2A tool installer.
     *
     * @param registry remote A2A card registry
     * @return remote A2A tool installer
     *
     * @since 2026-06-30
     */
    public static RemoteA2aToolInstaller create(A2ARemoteAgentCardRegistry registry) {
        return new RemoteA2aToolInstaller(registry);
    }

    /**
     * Creates a no-op remote A2A tool installer.
     *
     * @return no-op remote A2A tool installer
     *
     * @since 2026-06-30
     */
    public static RemoteA2aToolInstaller noop() {
        return new RemoteA2aToolInstaller(null);
    }

    /**
     * Installs remote A2A tools into the supplied agent when supported.
     *
     * @param agent target agent instance
     *
     * @since 2026-06-30
     */
    public void install(Object agent) {
        if (registry == null) {
            return;
        }
        if (agent instanceof String) {
            log.info("agent-id mode cannot install remote A2A tools in v1");
            return;
        }
        Optional<BaseAgent> target = resolveBaseAgent(agent);
        if (target.isEmpty()) {
            log.warn("Unsupported agent type for remote A2A tool install: {}",
                    agent == null ? "null" : agent.getClass().getName());
            return;
        }
        BaseAgent targetAgent = target.get();
        Installed state = installed.computeIfAbsent(targetAgent, key -> new Installed());
        synchronized (state) {
            syncWithCatalog(targetAgent, state);
        }
    }

    private void syncWithCatalog(BaseAgent targetAgent, Installed state) {
        List<RemoteA2aToolSpec> desired = registry.getAll().stream()
                .map(RemoteA2aToolInstaller::toSpec)
                .flatMap(Optional::stream)
                .toList();
        if (desired.equals(state.specs)) {
            return;
        }
        RemoteA2aInterruptRail previous = state.rail;
        if (previous != null) {
            targetAgent.unregisterRail(previous).toCompletableFuture().join();
        }
        RemoteA2aInterruptRail next = desired.isEmpty() ? null : new RemoteA2aInterruptRail(desired);
        // Guard boundary: rail registration can fail with any runtime fault
        // (synchronously or via the returned stage); the completion stage
        // converts it into the stage failure so the rollback below runs for
        // every registration fault without catching a base exception type.
        AtomicReference<Throwable> registrationFailure = new AtomicReference<>();
        CompletableFuture.runAsync(() -> {
            if (next != null) {
                targetAgent.registerRail(next).toCompletableFuture().join();
            }
        }, Runnable::run).whenComplete((unused, failure) -> {
            if (failure != null) {
                registrationFailure.set(failure);
            }
        });
        Throwable fault = unwrapStageFailure(registrationFailure.get());
        if (fault instanceof RuntimeException runtimeFailure) {
            rollback(targetAgent, previous, next);
            throw runtimeFailure;
        }
        if (fault instanceof Error error) {
            throw error;
        }
        state.specs = List.copyOf(desired);
        state.rail = next;
        if (next != null) {
            log.info("Installed remote A2A interrupt rail rail={} targetAgent={} tools={} toolDetails={}",
                    next.getClass().getSimpleName(),
                    targetAgent.getClass().getName(),
                    desired.stream().map(RemoteA2aToolSpec::toolName).toList(),
                    desired);
        } else {
            log.info("Uninstalled remote A2A interrupt rail targetAgent={} (catalog has no callable remote agents)",
                    targetAgent.getClass().getName());
        }
    }

    private static void rollback(BaseAgent targetAgent, RemoteA2aInterruptRail previous,
            RemoteA2aInterruptRail next) {
        if (next != null) {
            targetAgent.unregisterRail(next).toCompletableFuture().join();
        }
        if (previous != null) {
            targetAgent.registerRail(previous).toCompletableFuture().join();
        }
    }

    private static Throwable unwrapStageFailure(Throwable failure) {
        if (failure instanceof CompletionException completion && completion.getCause() != null) {
            return completion.getCause();
        }
        return failure;
    }

    private static Optional<RemoteA2aToolSpec> toSpec(RemoteAgentEntry entry) {
        AgentCard card = entry.card();
        if (card == null) {
            log.warn("Remote A2A agent card is unavailable for '{}', skip tool injection", entry.name());
            return Optional.empty();
        }
        if (card.skills() == null || card.skills().isEmpty()) {
            log.info("Remote A2A agent '{}' declares no skills, skip tool injection", entry.name());
            return Optional.empty();
        }
        return validToolName(entry.name())
                .map(toolName -> new RemoteA2aToolSpec(toolName, toolName, description(toolName, card),
                        INPUT_SCHEMA));
    }

    private static Optional<String> validToolName(String remoteAgentName) {
        if (remoteAgentName == null || remoteAgentName.isBlank()) {
            log.warn("Remote A2A agent name is blank, skip tool injection");
            return Optional.empty();
        }
        return Optional.of(remoteAgentName);
    }

    private static String description(String remoteAgentName, AgentCard card) {
        String skillDescriptions = skillDescriptions(card);
        if (!skillDescriptions.isBlank()) {
            return skillDescriptions;
        }
        if (card != null && card.description() != null && !card.description().isBlank()) {
            return card.description().trim();
        }
        return "Delegate this request to remote A2A agent '" + remoteAgentName + "'.";
    }

    private static String skillDescriptions(AgentCard card) {
        if (card == null || card.skills() == null || card.skills().isEmpty()) {
            return "";
        }
        return card.skills().stream()
                .map(AgentSkill::description)
                .filter(description -> description != null && !description.isBlank())
                .map(String::trim)
                .collect(java.util.stream.Collectors.joining("\n"));
    }

    /**
     * Per-agent installed state: the exact tool specs the current rail was
     * built from (change detection is value equality on the record specs) and
     * the rail this installer owns and may replace or unregister.
     */
    private static final class Installed {
        private List<RemoteA2aToolSpec> specs = List.of();

        private RemoteA2aInterruptRail rail;
    }

    private static Optional<BaseAgent> resolveBaseAgent(Object agent) {
        if (agent instanceof BaseAgent baseAgent) {
            return Optional.of(baseAgent);
        }
        if (agent instanceof DeepAgent deepAgent) {
            return Optional.ofNullable(deepAgent.getAgent());
        }
        return Optional.empty();
    }

    public record RemoteA2aToolSpec(String remoteAgentId, String toolName, String description,
                                    Map<String, Object> inputSchema) {
    }
}
