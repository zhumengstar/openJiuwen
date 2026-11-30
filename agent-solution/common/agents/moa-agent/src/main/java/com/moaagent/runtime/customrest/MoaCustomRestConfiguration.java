/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.customrest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.app.custom.rest.CustomRestProtocolAdapter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.autoconfigure.AutoConfiguration;

/**
 * custom_rest 适配层装配：openjiuwen.service.custom-rest.query-path 配置存在时注册适配器
 * （CustomRestAutoConfiguration 同条件激活 POST+SSE 端点），业务可替换协议适配器。
 *
 * @since 0.1.0
 */
@AutoConfiguration(beforeName = "com.openjiuwen.service.app.custom.rest.CustomRestAutoConfiguration")
@ConditionalOnProperty(prefix = "openjiuwen.service.custom-rest", name = "query-path")
public class MoaCustomRestConfiguration {
    private static final Logger LOGGER = LoggerFactory.getLogger(MoaCustomRestConfiguration.class);

    /**
     * moaCustomRestAdapter
     *
     * @ConditionalOnMissingBean：防 SUT 侧未来出现双适配器注册（当前仅本处提供）。
     * 业务装配入口须保证自定义协议 Bean 定义先于本配置注册。
     * @param objectMapper objectMapper
     * @return CustomRestProtocolAdapter
     */
    @Bean
    @ConditionalOnMissingBean(FrontendResponseFormatter.class)
    FrontendResponseFormatter moaFrontendResponseFormatter() {
        return new DefaultFrontendResponseFormatter();
    }

    @Bean
    @ConditionalOnMissingBean(CustomRestProtocolAdapter.class)
    CustomRestProtocolAdapter moaCustomRestAdapter(ObjectMapper objectMapper,
            FrontendResponseFormatter formatter) {
        LOGGER.info("[MOA-CUSTOM-REST] Registering MoaCustomRestAdapter");
        return new MoaCustomRestAdapter(objectMapper, formatter);
    }
}
