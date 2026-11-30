/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.autoconfigure;

import com.openjiuwen.agents.intent.api.IntentSuite;
import com.openjiuwen.agents.intent.deepagent.IntentDeepAgentBinder;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.IntentDeepAgentInstaller;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.RuntimeIntentCatalogCoordinator;
import com.openjiuwen.service.app.a2a.catalog.RemoteAgentCatalogChangedEvent;
import com.openjiuwen.service.app.hosting.HostedRemoteAgentCatalogs;
import com.openjiuwen.service.app.hosting.HostedRuntimeAssembler;

import org.springframework.context.event.EventListener;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Binds instance-local intent catalog state while reusing the configured matching algorithm.
 *
 * @since 0.1.2
 */
public final class HostedIntentAssembly implements HostedRuntimeAssembler.Extension {
    private final Supplier<IntentSuite> suites;
    private final IntentDeepAgentBinder binder;
    private final RuntimeConfiguredIntents configured;
    private final RuntimeIntentProperties properties;
    private final HostedRemoteAgentCatalogs catalogs;
    private final Map<String, RuntimeIntentCatalogCoordinator> coordinators = new ConcurrentHashMap<>();

    /**
     * Creates instance bindings using the application's configured Intent algorithm.
     *
     * @param suites factory for independent, initially empty suites
     * @param binder existing Core binding strategy
     * @param configured shared startup custom and fallback intents
     * @param properties common Intent installation options
     * @param catalogs effective remote directories
     */
    public HostedIntentAssembly(Supplier<IntentSuite> suites, IntentDeepAgentBinder binder,
            RuntimeConfiguredIntents configured, RuntimeIntentProperties properties,
            HostedRemoteAgentCatalogs catalogs) {
        this.suites = suites;
        this.binder = binder;
        this.configured = configured;
        this.properties = properties;
        this.catalogs = catalogs;
    }

    @Override
    public void configureHandler(HostedRuntimeAssembler.Assembly assembly) {
        if (!(assembly.handler() instanceof JiuwenCoreAgentExtHandler handler)
                || !catalogs.hasLocalConfiguration(assembly.agentId())) {
            return;
        }
        IntentSuite suite = suites.get();
        var catalog = catalogs.catalog(assembly.agentId());
        var coordinator = new RuntimeIntentCatalogCoordinator(suite, catalog, configured, assembly.agentId());
        coordinators.put(assembly.agentId(), coordinator);
        assembly.onClose(() -> coordinators.remove(assembly.agentId(), coordinator));
        coordinator.afterPropertiesSet();
        assembly.bind(IntentSuite.class, suite);
        assembly.bind(RuntimeIntentCatalogCoordinator.class, coordinator);
        handler.setIntentDeepAgentInstaller(new IntentDeepAgentInstaller(binder, suite, catalog,
                properties.isExposeAgentCardTools()));
    }

    /**
     * Refreshes only the originating instance's intent candidates after discovery retries.
     *
     * @param event instance or global directory update
     */
    @EventListener
    public void onCatalogChanged(RemoteAgentCatalogChangedEvent event) {
        if (event.agentId() == null) {
            return;
        }
        var coordinator = coordinators.get(event.agentId());
        if (coordinator != null) {
            coordinator.onRemoteAgentCatalogChanged(event);
        }
    }
}
