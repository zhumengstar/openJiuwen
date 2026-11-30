/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubManager;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubMiddlewareAutoConfiguration;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.SkillHubMiddlewareProperties;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation.SkillRefreshGate;
import com.openjiuwen.service.adapters.common.credential.CredentialDecryptor;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubCatalogProvider;

import io.opentelemetry.api.GlobalOpenTelemetry;
import io.opentelemetry.api.OpenTelemetry;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.nio.file.Path;
import java.util.UUID;

/**
 * Public assembly does not depend on either legacy provider interface or openjiuwen connection
 * settings.
 *
 * @since 2026-10-23
 */
@AutoConfiguration(after = SkillHubMiddlewareAutoConfiguration.class)
@EnableConfigurationProperties({SkillHubMiddlewareProperties.class, SkillSyncProperties.class})
@ConditionalOnProperty(prefix = "openjiuwen.service.middleware.skillhub", name = "enabled", havingValue = "true")
public class SkillSyncAutoConfiguration {
    /**
     * Coordinates directory publication with in-flight invocations.
     *
     * @return the coordinator bean
     */
    @Bean
    @ConditionalOnMissingBean
    public SkillPublicationCoordinator skillPublicationCoordinator() {
        return new SkillPublicationCoordinator();
    }

    /**
     * Owns the managed skill directory, its manifest and atomic publication.
     *
     * @param hub SkillHub middleware properties supplying the managed directory
     * @param coordinator publication coordinator guarding directory swaps
     * @return the manifest store bean
     */
    @Bean(destroyMethod = "")
    @ConditionalOnMissingBean
    public SkillManifestStore skillManifestStore(
            SkillHubMiddlewareProperties hub, SkillPublicationCoordinator coordinator) {
        if (
                hub.getType() == null || hub.getType().isBlank() || hub.getLocalDir() == null
                || hub.getLocalDir().isBlank()) {
            throw new IllegalArgumentException("SkillHub type and local-dir are required");
        }
        return new SkillManifestStore(Path.of(hub.getLocalDir()), hub.getType(), coordinator);
    }

    /**
     * Shared backoff state for hub request failures.
     *
     * @return the backoff bean
     */
    @Bean
    @ConditionalOnMissingBean
    public HubRequestBackoff hubRequestBackoff() {
        return new HubRequestBackoff();
    }

    /**
     * Loads the external visible and version rule files.
     *
     * @return the loader bean
     */
    @Bean
    @ConditionalOnMissingBean
    public ExternalListFileLoader externalListFileLoader() {
        return new ExternalListFileLoader();
    }

    /**
     * Exposes sync rounds as OpenTelemetry metrics.
     *
     * @param telemetry OpenTelemetry provider; falls back to the global instance
     * @return the metrics bean
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public SkillSyncMetrics skillSyncMetrics(ObjectProvider<OpenTelemetry> telemetry) {
        return new SkillSyncMetrics(telemetry.getIfAvailable(GlobalOpenTelemetry::get));
    }

    /**
     * Groups the five collaborators that make up the sync engine.
     *
     * @param catalogs catalog provider candidates used for reconciliation
     * @param store manifest store owning the managed directory
     * @param coordinator publication coordinator
     * @param backoff shared hub backoff state
     * @param loader external rule file loader
     * @return engine collaborator bundle
     */
    @Bean
    @ConditionalOnMissingBean
    SkillSyncEngineDependencies skillSyncEngineDependencies(
            ObjectProvider<SkillHubCatalogProvider> catalogs, SkillManifestStore store,
            SkillPublicationCoordinator coordinator, HubRequestBackoff backoff, ExternalListFileLoader loader) {
        return new SkillSyncEngineDependencies(
                requiredCatalog(catalogs, store), store, coordinator, backoff, loader);
    }

    private static SkillHubCatalogProvider requiredCatalog(
            ObjectProvider<SkillHubCatalogProvider> catalogs, SkillManifestStore store) {
        SkillHubCatalogProvider catalog = catalogs.getIfAvailable();
        if (catalog != null) {
            return catalog;
        }
        throw new IllegalArgumentException(
                "SkillHub type '" + store.adapterType() + "' has no catalog provider; supported types: [openjiuwen]"
                        + " or provide a SkillHubCatalogProvider bean");
    }

    /**
     * Groups optional validation and observation collaborators.
     *
     * @param decryptors credential decryptor provider
     * @param metrics metrics recorder for round outcomes
     * @param gate agent refresh gate used after publication
     * @return observer collaborator bundle
     */
    @Bean
    @ConditionalOnMissingBean
    SkillSyncObserverDependencies skillSyncObserverDependencies(
            ObjectProvider<CredentialDecryptor> decryptors, SkillSyncMetrics metrics, SkillRefreshGate gate) {
        return new SkillSyncObserverDependencies(decryptors, metrics, gate);
    }

    /**
     * Runs one preparation pass per round and commits it under the publication permit.
     *
     * @param hub SkillHub connection properties
     * @param settings sync behaviour settings (poll interval, concurrency, rules)
     * @param engine engine collaborator bundle
     * @param observers observer collaborator bundle
     * @return the sync service bean
     */
    @Bean(destroyMethod = "")
    @ConditionalOnMissingBean
    public SkillSyncService skillSyncService(
            SkillHubMiddlewareProperties hub, SkillSyncProperties settings, SkillSyncEngineDependencies engine,
            SkillSyncObserverDependencies observers) {
        settings.validate();
        // Validate management credentials during initialization, even when a missing decryptor
        // keeps the management endpoint disabled.
        new SkillHubCredentialResolver(observers.decryptors().getIfAvailable())
                .admin(settings.getEncryptedAdminToken());
        engine.loader().validateInline(hub, settings);
        SkillSyncService service = new SkillSyncService(UUID.randomUUID().toString(), hub, settings, engine.catalog(),
                engine.store(), engine.coordinator(), engine.backoff(), engine.loader());
        service.observe(observers.metrics());
        service.beforePublication(
                plan -> observers.gate().validatePublication(plan, engine.store().activeRoot()));
        return service;
    }

    private record SkillSyncEngineDependencies(
            SkillHubCatalogProvider catalog, SkillManifestStore store, SkillPublicationCoordinator coordinator,
            HubRequestBackoff backoff, ExternalListFileLoader loader) {
    }

    private record SkillSyncObserverDependencies(
            ObjectProvider<CredentialDecryptor> decryptors, SkillSyncMetrics metrics, SkillRefreshGate gate) {
    }

    /**
     * Schedules the next round after the previous one completes.
     *
     * @param service sync service to trigger
     * @param properties poll settings
     * @param backoff shared hub backoff state
     * @return the scheduler bean
     */
    @Bean(destroyMethod = "")
    @ConditionalOnMissingBean
    public SkillSyncScheduler skillSyncScheduler(
            SkillSyncService service, SkillSyncProperties properties, HubRequestBackoff backoff) {
        return new SkillSyncScheduler(service, properties, backoff);
    }

    /**
     * Starts and stops store, catalog and sync in one place.
     *
     * @param store manifest store
     * @param catalog catalog provider
     * @param service sync service
     * @param scheduler round scheduler
     * @param hub middleware properties supplying type and managed directory
     * @return the lifecycle coordinator bean
     */
    @Bean(initMethod = "start", destroyMethod = "stop")
    @ConditionalOnMissingBean
    public SkillHubLifecycleCoordinator skillHubLifecycleCoordinator(
            SkillManifestStore store, SkillHubCatalogProvider catalog, SkillSyncService service,
            SkillSyncScheduler scheduler, SkillHubMiddlewareProperties hub) {
        return new SkillHubLifecycleCoordinator(
                store, catalog, service, scheduler, hub.getType(), Path.of(hub.getLocalDir()));
    }

    /**
     * FEAT-005 compatibility facade over the unified lifecycle.
     *
     * @param lifecycle lifecycle coordinator
     * @param sync sync service
     * @param gate agent refresh gate
     * @return the manager bean
     */
    @Bean
    @ConditionalOnMissingBean
    public SkillHubManager skillHubManager(
            SkillHubLifecycleCoordinator lifecycle, SkillSyncService sync, SkillRefreshGate gate) {
        return new SkillHubManager(lifecycle, sync, gate);
    }
}
