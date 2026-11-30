/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.python;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.exec.NodeExecutionException;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/**
 * Security hardening for env scrub + SimpleJson depth + sandbox fail-closed guidance.
 *
 * @since 2026-08-28
 */
class PythonSecurityHardeningTest {
    @BeforeEach
    void disableSandboxAutoInstall() {
        SandboxPythonCodeExecutors.disableAutoInstall();
    }

    @AfterEach
    void clearSandboxState() {
        PythonCodeRunners.setSandboxExecutor(null);
        System.clearProperty("studio.dsl.sandbox.strict");
        System.clearProperty("studio.dsl.allow-local-code-exec");
    }

    @Test
    void allowLocalCodeExecOptsOutOfFailClosed() {
        Assumptions.assumeTrue(System.getenv("ALLOW_LOCAL_CODE_EXEC") == null,
                "ALLOW_LOCAL_CODE_EXEC env would shadow the property");
        System.setProperty("studio.dsl.allow-local-code-exec", "true");

        assertThat(PythonCodeRunners.isSandboxStrict()).isFalse();
    }

    @Test
    void explicitStrictWinsOverAllowLocalCodeExec() {
        Assumptions.assumeTrue(System.getenv("STUDIO_DSL_SANDBOX_STRICT") == null,
                "STUDIO_DSL_SANDBOX_STRICT env would shadow the property");
        System.setProperty("studio.dsl.allow-local-code-exec", "true");
        System.setProperty("studio.dsl.sandbox.strict", "true");

        assertThat(PythonCodeRunners.isSandboxStrict()).isTrue();
    }

    @Test
    void scrubSensitiveEnv_removesSecretKeys() {
        Map<String, String> env = new HashMap<>();
        env.put("PATH", "/usr/bin");
        env.put("OPENAI_API_KEY", "sk-test");
        env.put("MY_PASSWORD", "secret");
        env.put("AWS_SECRET_ACCESS_KEY", "x");
        env.put("SAFE_FLAG", "1");
        SubprocessPythonCodeExecutor.scrubSensitiveEnv(env);
        assertThat(env).containsOnlyKeys("PATH", "SAFE_FLAG");
    }

    @Test
    void simpleJson_rejectsDeepNesting() {
        StringBuilder sb = new StringBuilder();
        int depth = SubprocessPythonCodeExecutor.SimpleJson.MAX_DEPTH + 2;
        for (int i = 0; i < depth; i++) {
            sb.append("{\"a\":");
        }
        sb.append("1");
        for (int i = 0; i < depth; i++) {
            sb.append('}');
        }
        assertThatThrownBy(() -> SubprocessPythonCodeExecutor.SimpleJson.parse(sb.toString()))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("nesting");
    }

    @Test
    void simpleJson_decodesUnicodeEscape() throws IOException {
        Object v = SubprocessPythonCodeExecutor.SimpleJson.parse("{\"s\":\"\\u4e2d\\u6587\"}");
        assertThat(v).isEqualTo(Map.of("s", "\u4e2d\u6587"));
    }

    @Test
    void simpleJson_rejectsMalformedUnicodeEscape() {
        assertThatThrownBy(() -> SubprocessPythonCodeExecutor.SimpleJson.parse("{\"s\":\"\\uZZZZ\"}"))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("\\u");
    }

    @Test
    void simpleJson_rejectsUnknownEscape() {
        assertThatThrownBy(() -> SubprocessPythonCodeExecutor.SimpleJson.parse("{\"s\":\"\\x\"}"))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("invalid escape");
    }

    @Test
    void simpleJson_rejectsMalformedNumberLiteral() {
        assertThatThrownBy(() -> SubprocessPythonCodeExecutor.SimpleJson.parse("{\"n\":-}"))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("invalid number literal");
    }

    @Test
    void isSensitiveEnvKey_matchesCommonPatterns() {
        assertThat(SubprocessPythonCodeExecutor.isSensitiveEnvKey("DB_PASSWORD")).isTrue();
        assertThat(SubprocessPythonCodeExecutor.isSensitiveEnvKey("PATH")).isFalse();
    }

    @Test
    void sandboxWithoutHost_failsClosedWithActionableMessage() {
        Assumptions.assumeTrue(
                System.getenv("STUDIO_DSL_SANDBOX_STRICT") == null,
                "STUDIO_DSL_SANDBOX_STRICT env would shadow the fail-closed default");
        PythonCodeRunners.setSandboxExecutor(null);
        System.clearProperty("studio.dsl.sandbox.strict");

        assertThatThrownBy(() -> PythonCodeRunners.resolve("sandbox", "subprocess", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("STUDIO_DSL_SANDBOX_STRICT")
                .hasMessageContaining("studio.dsl.sandbox.strict")
                .hasMessageContaining("setSandboxExecutor");
    }

    @Test
    void sandboxSlotExecutor_failureCarriesRegistrationAndStrictGuidance() {
        PythonExecRequest request = new PythonExecRequest("c1", "print(1)", Map.of(), 1_000L, "python3");

        assertThatThrownBy(() -> new SandboxPythonCodeExecutor().execute(request))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("STUDIO_DSL_SANDBOX_STRICT")
                .hasMessageContaining("studio.dsl.sandbox.strict")
                .hasMessageContaining("setSandboxExecutor");
    }
}
