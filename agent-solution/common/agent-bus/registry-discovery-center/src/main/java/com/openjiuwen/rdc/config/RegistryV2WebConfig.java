/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.config;

import com.openjiuwen.rdc.api.v2.AuthenticationFilter;
import com.openjiuwen.rdc.api.v2.RateLimitGuard;
import com.openjiuwen.rdc.api.v2.RegistryAuthAdapter;
import com.openjiuwen.rdc.api.v2.RegistryUnifiedProperties;
import com.openjiuwen.rdc.api.v2.StaticTokenAuthAdapter;
import com.openjiuwen.rdc.api.v2.TenantContextFilter;
import com.openjiuwen.rdc.api.v2.TokenCipher;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Web wiring of the unified registry API v2 (FEAT-048 L2 §2.4): the
 * tenant-context, authentication and rate-limit filters registered for
 * {@code /v2/*} in documented order, plus the static-token auth adapter
 * binding.
 *
 * @since 0.1.0 (2026)
 */
@Configuration
public class RegistryV2WebConfig {
    /**
     * Registers the tenant-context filter (order 1).
     *
     * @return the filter registration
     */
    @Bean
    public FilterRegistrationBean<TenantContextFilter> unifiedTenantContextFilter() {
        FilterRegistrationBean<TenantContextFilter> registration =
                new FilterRegistrationBean<>(new TenantContextFilter());
        registration.addUrlPatterns("/v2/*");
        registration.setOrder(1);
        return registration;
    }

    /**
     * Registers the authentication filter (order 2) over the bound adapter,
     * enforcing the caller → tenant binding table from the properties.
     *
     * @param authAdapter the configured authentication adapter
     * @param properties the unified API properties
     * @return the filter registration
     */
    @Bean
    public FilterRegistrationBean<AuthenticationFilter> unifiedAuthenticationFilter(RegistryAuthAdapter authAdapter,
            RegistryUnifiedProperties properties) {
        FilterRegistrationBean<AuthenticationFilter> registration =
                new FilterRegistrationBean<>(new AuthenticationFilter(authAdapter,
                        () -> properties.getAuth().getCallerTenantBindings()));
        registration.addUrlPatterns("/v2/*");
        registration.setOrder(2);
        return registration;
    }

    /**
     * Registers the rate-limit guard (order 3).
     *
     * @param properties the unified API properties
     * @return the filter registration
     */
    @Bean
    public FilterRegistrationBean<RateLimitGuard> unifiedRateLimitGuard(RegistryUnifiedProperties properties) {
        FilterRegistrationBean<RateLimitGuard> registration = new FilterRegistrationBean<>(new RateLimitGuard(
                properties.getApi().getRateLimit().isEnabled(),
                properties.getApi().getRateLimit().getLimitPerMinute()));
        registration.addUrlPatterns("/v2/*");
        registration.setOrder(3);
        return registration;
    }

    /**
     * Binds the static-token auth adapter from the configured secret; an
     * {@code ENC(...)} secret needs a {@link TokenCipher} bean, otherwise
     * startup fails fast.
     *
     * @param properties the unified API properties
     * @param cipher the optional token cipher bean
     * @return the authentication adapter
     */
    @Bean
    public RegistryAuthAdapter unifiedRegistryAuthAdapter(RegistryUnifiedProperties properties,
            ObjectProvider<TokenCipher> cipher) {
        return new StaticTokenAuthAdapter(properties.getAuth().getToken(), cipher.getIfAvailable());
    }
}
