/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * SecretArgsMasking: prompt text and argument copies.
 */
class SecretArgsMaskingTest {
    @Test
    void permissionPromptTextMasked() {
        String text = "Tool `db_connect` requires permission.\nArguments: {type=postgresql, password=Abc123, user=u}";
        assertThat(SecretArgsMasking.maskText(text)).contains("password=***").contains("user=u")
                .doesNotContain("Abc123");
    }

    @Test
    void argumentCopyMaskedRecursivelyOriginalUntouched() {
        Map<String, Object> args = Map.of("connection", Map.of("api_key", "k1", "host", "h"),
                "items", List.of(Map.of("token", "t1")), "maxTokens", 10);
        Object masked = SecretArgsMasking.maskArgs(args);
        assertThat(masked.toString()).doesNotContain("k1").doesNotContain("t1").contains("host=h")
                .contains("maxTokens=10");
        assertThat(args.toString()).contains("k1");
    }
}
