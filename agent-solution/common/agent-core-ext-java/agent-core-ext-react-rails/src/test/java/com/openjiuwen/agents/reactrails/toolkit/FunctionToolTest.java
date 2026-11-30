/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * FunctionTool: card id equals the name, the handler gets the session, IllegalStateException becomes an error.
 */
class FunctionToolTest {
    @Test
    void cardAndHandlerAndErrors() {
        FunctionTool echo = new FunctionTool("echo_tool", "echo", Map.of("q", Map.of("type", "string")),
                List.of("q"), (args, session) -> Map.of("q", args.get("q"), "session", String.valueOf(session)));
        FunctionTool broken = new FunctionTool("broken_tool", "fails", Map.of(), List.of(), (args, session) -> {
            throw new IllegalStateException("needs a session");
        });

        assertThat(echo.getCard().getId()).isEqualTo("echo_tool");
        assertThat(echo.getCard().getInputParams()).containsEntry("required", List.of("q"));
        assertThat(echo.invoke(Map.of("q", "x"), Map.of("session", "s1"))).isEqualTo(Map.of("q", "x", "session", "s1"));
        assertThat(broken.invoke(Map.of(), null)).isEqualTo(Map.of("error", "needs a session"));
    }
}
