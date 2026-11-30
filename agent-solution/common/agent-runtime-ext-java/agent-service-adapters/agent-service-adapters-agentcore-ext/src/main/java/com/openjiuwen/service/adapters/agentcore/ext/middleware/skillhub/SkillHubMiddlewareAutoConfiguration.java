/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.openjiuwen.OpenJiuwenSkillHubCatalogAdapter;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.openjiuwen.OpenJiuwenSkillHubProvider;
import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillHubCredentialResolver;
import com.openjiuwen.service.adapters.common.credential.CredentialDecryptor;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubCatalogProvider;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * The legacy openjiuwen configuration is private to this adapter type.
 *
 * @since 2026-10-23
 */
@AutoConfiguration
@EnableConfigurationProperties(SkillHubMiddlewareProperties.class)
@ConditionalOnProperty(prefix = "openjiuwen.service.middleware.skillhub", name = "enabled", havingValue = "true")
public class SkillHubMiddlewareAutoConfiguration {
    /**
     * Builds the openJiuwen SkillHub provider from the middleware properties.
     *
     * @param properties SkillHub endpoint, auth type, encrypted token and local directory
     * @param decryptors optional credential decryptor; absent means the token is used as configured
     * @return the provider bean
     */
    @Bean
    @ConditionalOnMissingBean(OpenJiuwenSkillHubProvider.class)
    @ConditionalOnProperty(
            prefix = "openjiuwen.service.middleware.skillhub", name = "type", havingValue = "openjiuwen",
            matchIfMissing = true)
    public OpenJiuwenSkillHubProvider skillHubProvider(
            SkillHubMiddlewareProperties properties, ObjectProvider<CredentialDecryptor> decryptors) {
        if (properties.getEndpoint() == null || properties.getEndpoint().isBlank()) {
            throw new IllegalArgumentException("SkillHub openjiuwen endpoint is required");
        }
        return new OpenJiuwenSkillHubProvider(
                properties.getEndpoint(),
                new SkillHubCredentialResolver(decryptors.getIfAvailable()).outbound(properties.getEncryptedToken()),
                properties.getAuthType(),
                properties.getIdentityCheckUrl());
    }

    /**
     * Catalog face consumed by the sync round. Built straight from the openjiuwen provider;
     * a pluggable registry for other hub implementations is deferred to a later design.
     *
     * @param provider the openjiuwen provider bean
     * @return the neutral catalog view over it
     */
    @Bean
    @ConditionalOnMissingBean(SkillHubCatalogProvider.class)
    @ConditionalOnProperty(
            prefix = "openjiuwen.service.middleware.skillhub", name = "type", havingValue = "openjiuwen",
            matchIfMissing = true)
    public SkillHubCatalogProvider skillHubCatalogProvider(OpenJiuwenSkillHubProvider provider) {
        return new OpenJiuwenSkillHubCatalogAdapter(provider);
    }

    /**
     * Legacy installer kept for FEAT-005 callers; the unified lifecycle owns publication.
     *
     * @return the installer bean
     */
    @Bean
    @ConditionalOnMissingBean
    public SkillHubInstaller skillHubInstaller() {
        return new SkillHubInstaller();
    }
}
