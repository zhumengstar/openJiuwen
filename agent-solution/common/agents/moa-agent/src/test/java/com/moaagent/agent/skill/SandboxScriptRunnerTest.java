/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.SessionContextHolder;
import com.openjiuwen.core.common.logging.LoggingUtils;
import com.openjiuwen.core.sysop.BaseCodeOperation;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.result.ExecuteCodeData;
import com.openjiuwen.core.sysop.result.ExecuteCodeResult;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.Map;

/**
 * 验证 SandboxScriptRunner 的行为及回归场景。
 *
 * @since 0.1.0
 */
@ExtendWith(OutputCaptureExtension.class)
class SandboxScriptRunnerTest {
    private BaseCodeOperation code;
    private AgentSessionApi session;
    private SandboxScriptRunner runner;

    @BeforeEach
    void setup() {
        var sandbox = mock(SysOperation.class);
        code = mock(BaseCodeOperation.class);
        session = mock(AgentSessionApi.class);
        when(session.getSessionId()).thenReturn("sandbox-test");
        when(sandbox.getMode()).thenReturn(OperationMode.SANDBOX);
        when(sandbox.code()).thenReturn(code);
        runner = new SandboxScriptRunner(sandbox, 30);
    }

    @Test
    void recordsExitStatusWithoutStderrSourceOrInput(CapturedOutput output) {
        respond(new ExecuteCodeResult(0, "PRIVATE_MESSAGE", ExecuteCodeData.builder().exitCode(1)
                .stdout("PRIVATE_STDOUT").stderr("PRIVATE_STDERR").build()));
        var previous = SessionContextHolder.getCurrentSession();
        assertThatThrownBy(() -> runner.run(session, "PRIVATE_SOURCE", Map.of("secret", "PRIVATE_INPUT")))
                .isInstanceOf(IllegalStateException.class).hasMessage("Skill 沙箱执行失败");
        assertThat(SessionContextHolder.getCurrentSession()).isSameAs(previous);
        assertThat(output).contains("gatewayCode=0", "exitCode=1", "stderrLength=14", "stage=execute")
                .doesNotContain("PRIVATE_MESSAGE", "PRIVATE_SOURCE", "PRIVATE_INPUT", "PRIVATE_STDOUT",
                        "PRIVATE_STDERR");
    }

    @Test
    void malformedJsonHasParseStageAndNoOutputPreview(CapturedOutput output) {
        respond(new ExecuteCodeResult(0, "", ExecuteCodeData.builder().exitCode(0).stdout("PRIVATE_INVALID_JSON")
                .build()));
        assertThatThrownBy(() -> runner.run(session, "source", Map.of())).hasMessage("脚本输出必须是单个 JSON 对象");
        assertThat(output).contains("stage=parse_output").doesNotContain("PRIVATE_INVALID_JSON");
    }

    @Test
    void successfulJsonStillUsesStrictParsing() {
        respond(new ExecuteCodeResult(0, "", ExecuteCodeData.builder().exitCode(0).stdout("{\"allow\":true}").build()));
        assertThat(runner.run(session, "source", Map.of())).containsEntry("allow", true);
        respond(new ExecuteCodeResult(0, "", ExecuteCodeData.builder().exitCode(0).stdout("{} {}").build()));
        assertThatThrownBy(() -> runner.run(session, "source", Map.of())).hasMessage("脚本输出必须是单个 JSON 对象");
    }

    @Test
    void missingGatewayResultAndThrownExceptionHaveSafeDiagnostics(CapturedOutput output) {
        respond(null);
        assertThatThrownBy(() -> runner.run(session, "source", Map.of())).hasMessage("Skill 沙箱执行失败");
        when(code.executeCode(anyString(), eq("python"), eq(30), anyMap(), anyMap()))
                .thenThrow(new IllegalStateException("PRIVATE_CONNECTION_DETAIL"));
        assertThatThrownBy(() -> runner.run(session, "source", Map.of())).isInstanceOf(IllegalStateException.class);
        assertThat(output).contains("gatewayCode=null", "stage=execute", "errorType=IllegalStateException")
                .doesNotContain("PRIVATE_CONNECTION_DETAIL");
    }

    @Test
    void propagatesSessionIdToSandboxIsolationContext() {
        String previous = LoggingUtils.getSessionId();
        try {
            LoggingUtils.setSessionId("caller-session");
            when(code.executeCode(anyString(), eq("python"), eq(30), anyMap(), anyMap())).thenAnswer(invocation -> {
                assertThat(LoggingUtils.getSessionId()).isEqualTo("sandbox-test");
                return new ExecuteCodeResult(0, "", ExecuteCodeData.builder().exitCode(0).stdout("{}").build());
            });

            assertThat(runner.run(session, "source", Map.of())).isEmpty();
            assertThat(LoggingUtils.getSessionId()).isEqualTo("caller-session");
        } finally {
            LoggingUtils.setSessionId(previous);
        }
    }

    private void respond(ExecuteCodeResult result) {
        when(code.executeCode(anyString(), eq("python"), eq(30), anyMap(), anyMap())).thenReturn(result);
    }
}
