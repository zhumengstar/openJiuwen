/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.travel.hotel.skillhub;

import com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.openjiuwen.OpenJiuwenSkillHubProvider;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubConfig;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubProvider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;

/**
 * Example custom Skill Hub SPI used to demonstrate provider replacement in the hotel application.
 *
 * @since 0.1.2
 */
public final class HotelCustomSkillHubProvider implements SkillHubProvider {
    private static final Logger log = LoggerFactory.getLogger(HotelCustomSkillHubProvider.class);

    private SkillHubProvider delegate;

    @Override
    public void start(SkillHubConfig config, String decryptedToken) {
        log.info("Hotel custom SkillHub provider started adapter=hotel-custom");
        delegate = new OpenJiuwenSkillHubProvider(
                config.getEndpoint(), decryptedToken, config.getAuthType());
        delegate.start(config, decryptedToken);
    }

    @Override
    public boolean download(SkillHubConfig config, String decryptedToken) {
        log.info("Hotel custom SkillHub provider download invoked adapter=hotel-custom");
        return requireDelegate().download(config, decryptedToken);
    }

    @Override
    public boolean verify(Path skillPath) {
        log.info("Hotel custom SkillHub provider verify invoked adapter=hotel-custom");
        return requireDelegate().verify(skillPath);
    }

    @Override
    public void stop() {
        SkillHubProvider current = delegate;
        if (current != null) {
            current.stop();
        }
        log.info("Hotel custom SkillHub provider stopped adapter=hotel-custom");
    }

    private SkillHubProvider requireDelegate() {
        if (delegate == null) {
            throw new IllegalStateException("Hotel custom SkillHub provider has not been started");
        }
        return delegate;
    }
}
