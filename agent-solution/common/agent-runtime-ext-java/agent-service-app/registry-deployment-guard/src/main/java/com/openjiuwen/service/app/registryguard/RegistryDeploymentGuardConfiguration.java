/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.registryguard;

import com.openjiuwen.service.app.a2a.catalog.RemoteCatalogSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * Always-deployed startup guard for the direct-mode dynamic discovery (FEAT-062
 * L2 §4.7, §6.4, §7.3): when
 * {@code openjiuwen.service.a2a.registry.discovery.enabled=true} but no
 * {@link RemoteCatalogSource} bean is present, the unified-registry extension
 * is not deployed and the startup fails with deployment guidance instead of
 * running silently without dynamic targets.
 *
 * <p>The guard depends only on the runtime catalog SPI (zero coupling to the
 * extension artifacts) and reads the switch from the {@link Environment}, so
 * it stays executable in every packaging, with or without the extension jar.
 * Pure static deployments (switch off or absent) are unaffected, and the
 * runtime refresher keeps its source-absent idle behavior.</p>
 *
 * @since 0.1.4
 */
@AutoConfiguration
public class RegistryDeploymentGuardConfiguration {
    private static final Logger log = LoggerFactory.getLogger(RegistryDeploymentGuardConfiguration.class);

    private static final String DISCOVERY_ENABLED_PROPERTY = "openjiuwen.service.a2a.registry.discovery.enabled";

    /**
     * Provides the singletons-phase guard callback: a missing extension under
     * an explicitly enabled dynamic discovery aborts the startup before the
     * application becomes ready.
     *
     * @param environment the application environment carrying the switch
     * @param sources the remote catalog source provider
     * @return the guard callback
     */
    @Bean
    public SmartInitializingSingleton registryDeploymentGuard(Environment environment,
            ObjectProvider<RemoteCatalogSource> sources) {
        return () -> {
            boolean enabled = environment.getProperty(DISCOVERY_ENABLED_PROPERTY, Boolean.class, false);
            if (!enabled) {
                return;
            }
            if (sources.getIfAvailable() == null) {
                throw new IllegalStateException("Dynamic discovery is enabled (" + DISCOVERY_ENABLED_PROPERTY
                        + "=true) but no RemoteCatalogSource bean is present: the unified-registry extension "
                        + "(com.openjiuwen:agent-service-app-direct-registry) is not deployed. Deploy the "
                        + "extension artifact or disable the switch to stay on static discovery");
            }
            log.info("Dynamic discovery is enabled and the unified-registry extension is deployed");
        };
    }
}
