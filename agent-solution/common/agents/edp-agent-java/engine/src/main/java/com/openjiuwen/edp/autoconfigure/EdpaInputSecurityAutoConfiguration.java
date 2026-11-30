/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.autoconfigure;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.edp.config.EdpaSpringBootConfig;
import com.openjiuwen.edp.security.EdpaInputSecurityFilter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;

/**
 * 注册 API 输入安全 Filter（Bug 190）：对北向入口 {@code /a2a}、{@code /a2a/*}、{@code /v1/*}
 * 做请求体大小与内容边界校验，见 {@link EdpaInputSecurityFilter}。
 *
 * <p>激活条件：Servlet Web 应用，且 {@code deep-agent.input-security.enabled} 未显式置为
 * {@code false}（默认开启）。Filter 顺序设为 100，排在 OTel（0）与 trajectory（-10）之后，
 * 保证被拒绝的请求仍会留下 trace 记录。</p>
 *
 * @since 0.1.3
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = "deep-agent.input-security", name = "enabled",
        havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(EdpaSpringBootConfig.class)
public class EdpaInputSecurityAutoConfiguration {
    private static final Logger LOGGER = LoggerFactory.getLogger(EdpaInputSecurityAutoConfiguration.class);

    /**
     * 输入安全 Filter 的执行顺序，排在 OTel/trajectory 追踪 Filter 之后。
     */
    private static final int FILTER_ORDER = 100;

    @Bean
    FilterRegistrationBean<EdpaInputSecurityFilter> edpaInputSecurityFilter(EdpaSpringBootConfig config,
            ObjectProvider<ObjectMapper> objectMapperProvider) {
        EdpaSpringBootConfig.InputSecurityConfig inputSecurity = config.getInputSecurity();
        ObjectMapper objectMapper = objectMapperProvider.getIfAvailable(ObjectMapper::new);
        LOGGER.info("[EDP-INPUT-SECURITY] filter enabled: maxBodySize={} maxPartsCount={} maxTextLength={}",
                inputSecurity.getMaxBodySize(), inputSecurity.getMaxPartsCount(), inputSecurity.getMaxTextLength());

        FilterRegistrationBean<EdpaInputSecurityFilter> registration = new FilterRegistrationBean<>();
        registration.setFilter(new EdpaInputSecurityFilter(inputSecurity, objectMapper));
        registration.addUrlPatterns("/a2a", "/a2a/*", "/v1/*");
        registration.setOrder(FILTER_ORDER);
        return registration;
    }
}
