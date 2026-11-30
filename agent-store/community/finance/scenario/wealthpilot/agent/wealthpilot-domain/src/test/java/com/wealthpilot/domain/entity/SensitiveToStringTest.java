/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.entity;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 含密实体 toString 打码回归（发现 #4）：Lombok @Data 生成的 toString 不得携带明文 token——
 * API 出口经 TokenMasker 打码，toString 是日志/异常拼接的潜伏出口，必须同样设防
 * （@ToString.Exclude）。getter/equals 行为不受影响。
 */
class SensitiveToStringTest {
    /**
     * 测试用假值（非任何真实凭据）
     */
    private static final String FAKE_FIELD_VALUE = "FAKE-FIELD-VALUE-FOR-MASKING-TEST";

    @Test
    void modelConfigToStringExcludesToken() {
        ModelConfig config = new ModelConfig();
        config.setId(1);
        config.setName("主对话模型");
        config.setBaseUrl("https://gw.example/v1");
        config.setModel("glm-4.6");
        config.setToken(FAKE_FIELD_VALUE);

        String s = config.toString();
        assertThat(s).doesNotContain(FAKE_FIELD_VALUE);
        assertThat(s).doesNotContain("token="); // 字段整体排除，而非打码后保留键名
        assertThat(s).contains("主对话模型").contains("glm-4.6"); // 其余字段照常
        assertThat(config.getToken()).isEqualTo(FAKE_FIELD_VALUE); // getter 不受影响
    }

    @Test
    void mcpServerToStringExcludesApiToken() {
        McpServer server = new McpServer();
        server.setId(2);
        server.setName("customer-mcp");
        server.setUrl("http://localhost:9000/mcp");
        server.setApiToken(FAKE_FIELD_VALUE);

        String s = server.toString();
        assertThat(s).doesNotContain(FAKE_FIELD_VALUE);
        assertThat(s).doesNotContain("apiToken=");
        assertThat(s).contains("customer-mcp");
        assertThat(server.getApiToken()).isEqualTo(FAKE_FIELD_VALUE);
    }
}
