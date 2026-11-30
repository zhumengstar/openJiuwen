/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.travel.hotel.skillhub;

import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubProvider;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

/**
 * Profile-scoped Skill Hub fixtures exposed by the hotel example application.
 *
 * @since 0.1.2
 */
@Configuration(proxyBeanMethods = false)
public class HotelSkillHubProfileConfiguration {
    /**
     * Replace the default Provider while preserving the same external Skill Hub protocol.
     *
     * @return hotel example custom Provider
     */
    @Bean
    @Profile("skillhub-custom-provider")
    SkillHubProvider hotelCustomSkillHubProvider() {
        return new HotelCustomSkillHubProvider();
    }
}
