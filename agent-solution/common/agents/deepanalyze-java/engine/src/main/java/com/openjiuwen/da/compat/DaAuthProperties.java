/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 服务间认证配置（deepanalyze.auth.*）：DA 后端到宿主的共享密钥入站校验。
 *
 * @since 0.1.1
 */
@ConfigurationProperties(prefix = "deepanalyze.auth")
public class DaAuthProperties {
    /** 认证过滤器开关；启用后 /agent/** 请求必须携带合法 X-Engine-Secret。 */
    private boolean enabled;

    /** 共享密钥（经配置面注入，禁止硬编码；启用时必填，缺失即启动失败）。
     *  FEAT-043 体系化认证合入后升级为该体系下的凭据来源。 */
    private String engineSecret = "";

    /**
     * 读取开关。
     *
     * @return 开关值
     */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * 设置开关。
     *
     * @param enabled 开关值
     */
    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    /**
     * 读取共享密钥。
     *
     * @return 密钥
     */
    public String getEngineSecret() {
        return engineSecret;
    }

    /**
     * 设置共享密钥。
     *
     * @param engineSecret 密钥
     */
    public void setEngineSecret(String engineSecret) {
        this.engineSecret = engineSecret;
    }
}
