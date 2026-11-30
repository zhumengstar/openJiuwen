/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.openjiuwen.OpenJiuwenSkillHubProvider;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.ExternalListFileLoader;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillHubCredentialResolver;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillManifestStore;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillPublicationCoordinator;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillSyncAutoConfiguration;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillSyncProperties;
import com.openjiuwen.service.adapters.common.credential.CredentialDecryptor;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubProvider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Auto-configuration for SkillHub runtime access (runtime dynamic skill discovery).
 *
 * <p>Activated by the independent switch
 * {@code openjiuwen.service.middleware.skillhub.runtime-access.enabled=true}
 * (default false), reusing the same {@code skillhub.*} config tree and runtime
 * {@code CredentialDecryptor}. It does NOT hang off {@code SkillHubManager.start()}'s
 * batch-download lifecycle; the startup pull chain
 * ({@code skillhub.enabled}) and this chain are mutually independent.
 *
 * <p>When synchronization is enabled the component reads its published cache and
 * owns no provider. Independent on-demand access owns a private provider/cache.
 *
 * @since 2026-09-16
 */
@AutoConfiguration(after = SkillSyncAutoConfiguration.class)
@EnableConfigurationProperties({SkillHubMiddlewareProperties.class, SkillSyncProperties.class})
@ConditionalOnProperty(
        prefix = "openjiuwen.service.middleware.skillhub.runtime-access", name = "enabled", havingValue = "true")
@ConditionalOnClass(name = "com.openjiuwen.core.runner.RunnerConfig")
public class SkillHubRuntimeAccessAutoConfiguration {
    private static final Logger log = LoggerFactory.getLogger(SkillHubRuntimeAccessAutoConfiguration.class);

    /**
     * Groups the optional published-cache collaborators.
     *
     * @param stores published manifest store provider
     * @param coordinators publication coordinator provider
     * @param loaders external list file loader provider
     * @return published-cache collaborator bundle
     */
    @Bean
    @ConditionalOnMissingBean
    SkillHubRuntimeAccessDependencies skillHubRuntimeAccessDependencies(
            ObjectProvider<SkillManifestStore> stores, ObjectProvider<SkillPublicationCoordinator> coordinators,
            ObjectProvider<ExternalListFileLoader> loaders) {
        return new SkillHubRuntimeAccessDependencies(stores, coordinators, loaders);
    }

    /**
     * SkillHubRuntimeAccess bean (started; closed with the Spring context).
     *
     * @param properties the SkillHub middleware properties (endpoint, authType, encryptedToken, localDir)
     * @param sync sync properties carrying the visible and version rules
     * @param dependencies published-cache collaborator bundle
     * @param decryptorProvider the credential decryptor provider (optional)
     * @return the started SkillHubRuntimeAccess bean
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(SkillHubRuntimeAccess.class)
    public SkillHubRuntimeAccess skillHubRuntimeAccess(
            SkillHubMiddlewareProperties properties, SkillSyncProperties sync,
            SkillHubRuntimeAccessDependencies dependencies, ObjectProvider<CredentialDecryptor> decryptorProvider) {
        SkillHubRuntimeAccess access;
        if (properties.isEnabled()) {
            access = new SkillHubRuntimeAccess(
                    properties, sync, dependencies.stores().getObject(), dependencies.coordinators().getObject(),
                    dependencies.loaders().getObject());
        } else if (!"openjiuwen".equals(properties.getType())) {
            access = SkillHubRuntimeAccess.unsupported(properties.getType());
        } else {
            String decryptedToken = new SkillHubCredentialResolver(decryptorProvider.getIfAvailable())
                    .outbound(properties.getEncryptedToken());
            validateEndpoint(properties.getEndpoint());
            SkillHubProvider provider = new OpenJiuwenSkillHubProvider(
                    properties.getEndpoint(), decryptedToken, properties.getAuthType());
            access = new SkillHubRuntimeAccess(provider, properties, decryptedToken);
        }
        access.start();
        log.info("SkillHub runtime-access activated mode={}", properties.isEnabled() ? "PUBLISHED" : "INDEPENDENT");
        return access;
    }

    private record SkillHubRuntimeAccessDependencies(
            ObjectProvider<SkillManifestStore> stores, ObjectProvider<SkillPublicationCoordinator> coordinators,
            ObjectProvider<ExternalListFileLoader> loaders) {
    }

    private static void validateEndpoint(String endpoint) {
        if (endpoint == null || endpoint.isBlank()) {
            throw new IllegalArgumentException(
                    "SkillHub endpoint is not configured" + " -"
                    + " set openjiuwen.service.middleware.skillhub.endpoint");
        }
    }
}
