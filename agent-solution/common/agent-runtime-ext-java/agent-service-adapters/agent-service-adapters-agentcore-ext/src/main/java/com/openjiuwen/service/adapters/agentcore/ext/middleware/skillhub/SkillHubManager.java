/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub;

import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation.SkillInvocationGuard;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation.SkillRefreshGate;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.openjiuwen.OpenJiuwenSkillHubCatalogAdapter;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.openjiuwen.OpenJiuwenSkillHubProvider;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.ExternalListFileLoader;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.HubRequestBackoff;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillHubLifecycleCoordinator;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillManifestStore;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillPublicationCoordinator;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillSyncProperties;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillSyncScheduler;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillSyncService;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubConfig;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubProvider;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * FEAT-005 compatibility facade. All downloads, accounting and retry belong to the unified sync
 * lifecycle.
 *
 * @since 2026-10-23
 */
public class SkillHubManager {
    private final SkillHubLifecycleCoordinator lifecycle;
    private final SkillSyncService sync;
    private final SkillRefreshGate gate;
    private final SkillInvocationGuard invocations;

    public SkillHubManager(SkillHubLifecycleCoordinator lifecycle, SkillSyncService sync, SkillRefreshGate gate) {
        this.lifecycle = lifecycle;
        this.sync = sync;
        this.gate = gate;
        this.invocations = new SkillInvocationGuard(sync::acquireUsage, Duration.ofSeconds(60));
    }

    /**
     * Existing constructor retained for embedded openjiuwen callers. It assembles the unified
     * sync lifecycle around the openjiuwen catalog adapter; other hub implementations are not
     * pluggable yet.
     *
     * @param provider must be the openjiuwen provider
     * @param installer legacy installer, unused by the unified lifecycle
     * @param config skillhub connection config
     * @param token already-decrypted plaintext token
     */
    public SkillHubManager(
            SkillHubProvider provider, SkillHubInstaller installer, SkillHubConfig config, String token) {
        if (!(provider instanceof OpenJiuwenSkillHubProvider openJiuwen)) {
            throw new IllegalArgumentException(
                    "SkillHubManager requires the openjiuwen SkillHubProvider implementation");
        }
        SkillHubMiddlewareProperties hub = new SkillHubMiddlewareProperties();
        hub.setEnabled(config.isEnabled());
        hub.setLocalDir(config.getLocalDir());
        SkillSyncProperties settings = new SkillSyncProperties();
        SkillPublicationCoordinator publication = new SkillPublicationCoordinator();
        SkillManifestStore store = new SkillManifestStore(Path.of(config.getLocalDir()), "openjiuwen", publication);
        var catalog = new OpenJiuwenSkillHubCatalogAdapter(openJiuwen);
        HubRequestBackoff backoff = new HubRequestBackoff();
        sync = new SkillSyncService(
                UUID.randomUUID().toString(), hub, settings, catalog, store, publication, backoff,
                new ExternalListFileLoader());
        lifecycle = new SkillHubLifecycleCoordinator(
                store, catalog, sync, new SkillSyncScheduler(sync, settings, backoff), "openjiuwen",
                Path.of(config.getLocalDir()));
        gate = new SkillRefreshGate();
        invocations = new SkillInvocationGuard(sync::acquireUsage, Duration.ofSeconds(60));
    }

    /**
     * Starts the unified SkillHub lifecycle: manifest store, catalog adapter, sync service and
     * scheduler.
     */
    public void start() {
        lifecycle.start();
    }

    /**
     * Stops the lifecycle and releases its background resources.
     */
    public void stop() {
        lifecycle.stop();
    }

    /**
     * Fails closed until the first sync round has published, so hosted transports reject work
     * instead of running with an empty registry.
     */
    public void requireSkillsReady() {
        if (!sync.skillsAvailable()) {
            throw new SkillsNotReadyException();
        }
    }

    /**
     * Registers an agent and refreshes it to the published snapshot.
     *
     * @param agent Core agent, or a DeepAgent wrapper around one
     */
    public void register(Object agent) {
        register(agent, null);
    }

    /**
     * Registers an agent while reusing an inherited invocation context, so child work keeps the
     * directory lease.
     *
     * @param agent Core agent, or a DeepAgent wrapper around one
     * @param inherited context captured by the enclosing invocation, or null
     */
    public void register(Object agent, SkillInvocationGuard.InvocationContext inherited) {
        requireSkillsReady();
        Optional<BaseAgent> resolved = resolve(agent);
        if (resolved.isPresent()) {
            BaseAgent base = resolved.get();
            try (var usage = invocations.begin(base, inherited)) {
                gate.refreshAndVerify(base, sync.publishedSnapshot(), gate.roots(base));
            }
        }
    }

    /**
     * Re-runs the refresh for an already registered agent, for example after its business roots
     * changed.
     *
     * @param agent Core agent, or a DeepAgent wrapper around one
     */
    public void reregister(Object agent) {
        Optional<BaseAgent> resolved = resolve(agent);
        requireSkillsReady();
        if (resolved.isPresent()) {
            BaseAgent base = resolved.get();
            try (var usage = invocations.begin(base)) {
                gate.markBusinessRootsDirty(base);
                gate.refreshAndVerify(base, sync.publishedSnapshot(), gate.roots(base));
            }
        }
    }

    public SkillSyncService syncService() {
        return sync;
    }

    /**
     * Unwraps the Core agent that actually holds a skill registry.
     *
     * @param agent Core agent, a DeepAgent wrapper, or an unrelated object
     * @return the Core agent to refresh, empty when the argument carries no registry
     */
    private static Optional<BaseAgent> resolve(Object agent) {
        if (agent instanceof BaseAgent base) {
            return Optional.of(base);
        }
        return agent instanceof DeepAgent deep ? Optional.ofNullable(deep.getAgent()) : Optional.empty();
    }

    List<Path> getVerifiedSkillPaths() {
        var snapshot = sync.publishedSnapshot();
        return snapshot.records().stream().map(record -> snapshot.activeRoot().resolve(record.relativePath())).toList();
    }

    List<Path> getRegisteredList() {
        return getVerifiedSkillPaths();
    }

    boolean isBackgroundRetryActiveForTest() {
        return !sync.initialTargetSatisfied();
    }
}
