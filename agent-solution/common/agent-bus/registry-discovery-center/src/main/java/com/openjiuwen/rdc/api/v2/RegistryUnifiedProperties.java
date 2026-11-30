/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.api.v2;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;
import java.util.Set;

/**
 * Unified registry API v2 configuration ({@code openjiuwen.registry.*},
 * FEAT-048 L2 §3.1/§3.4). Bound via
 * {@code RegistryV2BackendConfig}'s {@code @EnableConfigurationProperties}.
 *
 * @since 0.1.0 (2026)
 */
@ConfigurationProperties(prefix = "openjiuwen.registry")
public class RegistryUnifiedProperties {
    private String backend = "self";

    private Set<String> registrationPaths = Set.of("push");

    private int drainingGraceSeconds = 30;

    private String routeHandleSecret = "";

    private Heartbeat heartbeat = new Heartbeat();

    private Auth auth = new Auth();

    private Api api = new Api();

    public String getBackend() {
        return backend;
    }

    public void setBackend(String backend) {
        this.backend = backend;
    }

    public Set<String> getRegistrationPaths() {
        return registrationPaths;
    }

    public void setRegistrationPaths(Set<String> registrationPaths) {
        this.registrationPaths = registrationPaths;
    }

    public int getDrainingGraceSeconds() {
        return drainingGraceSeconds;
    }

    public void setDrainingGraceSeconds(int drainingGraceSeconds) {
        this.drainingGraceSeconds = drainingGraceSeconds;
    }

    public String getRouteHandleSecret() {
        return routeHandleSecret;
    }

    public void setRouteHandleSecret(String routeHandleSecret) {
        this.routeHandleSecret = routeHandleSecret;
    }

    public Heartbeat getHeartbeat() {
        return heartbeat;
    }

    public void setHeartbeat(Heartbeat heartbeat) {
        this.heartbeat = heartbeat;
    }

    public Auth getAuth() {
        return auth;
    }

    public void setAuth(Auth auth) {
        this.auth = auth;
    }

    public Api getApi() {
        return api;
    }

    public void setApi(Api api) {
        this.api = api;
    }

    /**
     * Heartbeat contract issued to registered instances.
     */
    public static class Heartbeat {
        private int intervalSeconds = 10;

        private int ttlSeconds = 30;

        public int getIntervalSeconds() {
            return intervalSeconds;
        }

        public void setIntervalSeconds(int intervalSeconds) {
            this.intervalSeconds = intervalSeconds;
        }

        public int getTtlSeconds() {
            return ttlSeconds;
        }

        public void setTtlSeconds(int ttlSeconds) {
            this.ttlSeconds = ttlSeconds;
        }
    }

    /**
     * Static-token authentication settings.
     */
    public static class Auth {
        private String adapter = "static-token";

        private String token = "";

        /**
         * Logical caller → tenant binding table (FEAT-048 L2 §3.4): a caller
         * carrying {@code X-Caller-Ref} bound to one tenant is rejected with
         * 403 TENANT_MISMATCH when the request tenant differs. Callers without
         * a header or without a binding entry are audited only, not blocked.
         */
        private Map<String, String> callerTenantBindings = Map.of();

        public String getAdapter() {
            return adapter;
        }

        public void setAdapter(String adapter) {
            this.adapter = adapter;
        }

        public String getToken() {
            return token;
        }

        public void setToken(String token) {
            this.token = token;
        }

        public Map<String, String> getCallerTenantBindings() {
            return callerTenantBindings;
        }

        public void setCallerTenantBindings(Map<String, String> callerTenantBindings) {
            this.callerTenantBindings = callerTenantBindings;
        }
    }

    /**
     * Unified API request-rate guard settings.
     */
    public static class Api {
        private RateLimit rateLimit = new RateLimit();

        public RateLimit getRateLimit() {
            return rateLimit;
        }

        public void setRateLimit(RateLimit rateLimit) {
            this.rateLimit = rateLimit;
        }
    }

    /**
     * Per-tenant fixed-window rate limit.
     */
    public static class RateLimit {
        private boolean enabled = true;

        private int limitPerMinute = 600;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public int getLimitPerMinute() {
            return limitPerMinute;
        }

        public void setLimitPerMinute(int limitPerMinute) {
            this.limitPerMinute = limitPerMinute;
        }
    }
}
