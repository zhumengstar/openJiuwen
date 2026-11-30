/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import com.openjiuwen.service.adapters.common.credential.CredentialDecryptor;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Registers the authenticated management routes for sync status and manual triggers.
 *
 * @since 2026-10-23
 */
@AutoConfiguration(after = SkillSyncAutoConfiguration.class)
@ConditionalOnBean({SkillSyncService.class, CredentialDecryptor.class})
@Conditional(SkillSyncManagementAutoConfiguration.HasAdminToken.class)
public class SkillSyncManagementAutoConfiguration {
    /**
     * Management controller; only registered when an admin token can be resolved.
     *
     * @param service sync service to report on
     * @param properties sync settings carrying the encrypted token
     * @param decryptor credential decryptor
     * @return the controller bean
     */
    @Bean
    @ConditionalOnMissingBean
    public SkillSyncController skillSyncController(
            SkillSyncService service, SkillSyncProperties properties, CredentialDecryptor decryptor) {
        String admin = new SkillHubCredentialResolver(decryptor).admin(properties.getEncryptedAdminToken())
                .orElseThrow();
        return new SkillSyncController(service, admin);
    }

    /**
     * Registers the management routes only when an encrypted admin token is configured.
     *
     * @since 2026-10-23
     */
    public static final class HasAdminToken implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            String encrypted = context.getEnvironment()
                    .getProperty("openjiuwen.service.middleware.skillhub.sync.encrypted-admin-token");
            return encrypted != null && !encrypted.isBlank();
        }
    }
}
