/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync.SkillPublicationCoordinator;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

import java.time.Duration;
import java.util.concurrent.TimeoutException;

/**
 * Skill prerequisites used by the SkillHub publication chain.
 *
 * @since 2026-10-23
 */
@AutoConfiguration
@ConditionalOnClass(name = "com.openjiuwen.core.singleagent.skills.SkillUtil")
public class SkillSysOpAutoConfiguration {
    /**
     * Local sysop fallback used when the host exposes no execution channel.
     *
     * @param enabled whether the fallback card may be bound
     * @param workDir working directory reported on the fallback card
     * @return configured fallback component
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(
            prefix = "openjiuwen.service.middleware.skillhub", name = "enabled", havingValue = "true")
    public LocalSysOpFallback localSysOpFallback(
            @Value("${openjiuwen.service.middleware.skillhub.sync.sysop-fallback.enabled:true}") boolean enabled,
            @Value("${openjiuwen.service.middleware.skillhub.sync.sysop-fallback.work-dir:}") String workDir) {
        return LocalSysOpFallback.of(enabled, workDir);
    }

    /**
     * Refresh gate shared by every agent registration.
     *
     * @param fallback local sysop fallback bound during refresh
     * @return the gate bean
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(
            prefix = "openjiuwen.service.middleware.skillhub", name = "enabled", havingValue = "true")
    public SkillRefreshGate skillRefreshGate(LocalSysOpFallback fallback) {
        return new SkillRefreshGate(fallback);
    }

    /**
     * Invocation guard bound to the publication coordinator when directory publishing is enabled.
     *
     * @param coordinators optional coordinator provider; absent means no directory permit is
     * required
     * @return the guard bean
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(
            prefix = "openjiuwen.service.middleware.skillhub", name = "enabled", havingValue = "true")
    public SkillInvocationGuard skillInvocationGuard(ObjectProvider<SkillPublicationCoordinator> coordinators) {
        return new SkillInvocationGuard(timeout -> {
            SkillPublicationCoordinator coordinator = coordinators.getIfAvailable();
            if (coordinator == null) {
                return () -> {
                };
            }
            try {
                return coordinator.acquireUsage(timeout);
            } catch (InterruptedException interrupted) {
                // G.CON.10: no interrupt-bit restore here; the rethrown exception carries the cause.
                throw new IllegalStateException("Interrupted waiting for skills", interrupted);
            } catch (TimeoutException timeoutFailure) {
                throw new IllegalStateException("Skills are not ready", timeoutFailure);
            }
        }, Duration.ofSeconds(60));
    }
}
