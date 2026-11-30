/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 用户侧 BYOK 端点校验单测。2026-09-09 用户决策起仅格式校验（http/https + host 非空）；
 * 原 SSRF 私网段/DNS 判段已移除——部分云厂商 VPC 会把其公网服务域名解析到
 * 100.64/10 云内 VIP 造成误杀（模型推理服务域名等），内网模型服务为合法 BYOK 场景。
 */
class ModelValidatorEndpointTest {
    private final ModelValidator validator = new ModelValidator(enc -> "k");

    @Test
    void httpAndHttpsEndpointsPass() {
        // 公网服务域名
        assertDoesNotThrow(() -> validator.validateUserEndpoint("https://api.example.com/compatible-mode/v1"));
        // 内网 IP/环回/IPv6 唯一本地（原 SSRF 拒绝段，现按决策放行）
        assertDoesNotThrow(() -> validator.validateUserEndpoint("http://example.internal:8000/v1"));
        assertDoesNotThrow(() -> validator.validateUserEndpoint("https://example.internal/v1"));
        assertDoesNotThrow(() -> validator.validateUserEndpoint("http://127.0.0.1:11434/v1"));
        // ⚠️ 2026-10-21：此处原为脱敏占位符 `__YOUR_IP_ADDRESS__`——下划线是非法主机名字符，
        // `URI.create` 解析不出 host，校验必然抛「缺少主机名」（该用例恒失败）。改用 IPv6 唯一本地
        // 地址（RFC 4193 ULA，非任何真实基础设施），同时覆盖带方括号主机的解析路径。
        assertDoesNotThrow(() -> validator.validateUserEndpoint("http://[fd00::1]/v1"));
    }

    @Test
    void malformedAndBlankRejected() {
        assertThrows(IllegalArgumentException.class, () -> validator.validateUserEndpoint(""));
        assertThrows(IllegalArgumentException.class, () -> validator.validateUserEndpoint("   "));
        IllegalArgumentException noScheme = assertThrows(IllegalArgumentException.class,
            () -> validator.validateUserEndpoint("not-a-url"));
        assertTrue(noScheme.getMessage().contains("http"));
        assertThrows(IllegalArgumentException.class, () -> validator.validateUserEndpoint("ftp://x.example/v1"));
        IllegalArgumentException noHost = assertThrows(IllegalArgumentException.class,
            () -> validator.validateUserEndpoint("https:///v1"));
        assertTrue(noHost.getMessage().contains("主机"));
    }
}
