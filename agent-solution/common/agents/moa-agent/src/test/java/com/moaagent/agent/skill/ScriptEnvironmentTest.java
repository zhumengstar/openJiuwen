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
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.moaagent.agent.skill.environment.ScriptEnvironmentBinding;
import com.moaagent.agent.skill.environment.ScriptEnvironmentBindings;
import com.moaagent.agent.skill.environment.ScriptEnvironmentContext.Stage;
import com.moaagent.agent.skill.environment.ScriptEnvironmentContext;
import com.moaagent.agent.skill.environment.ScriptEnvironmentProvider;
import com.openjiuwen.core.session.AgentSessionApi;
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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 验证 ScriptEnvironment 的行为及回归场景。
 *
 * @since 0.1.0
 */
@ExtendWith(OutputCaptureExtension.class)
class ScriptEnvironmentTest {
    private SysOperation sandbox;
    private BaseCodeOperation code;
    private AgentSessionApi session;
    private final List<Map<String, String>> environments = new ArrayList<>();

    @BeforeEach
    void setup() {
        sandbox = mock(SysOperation.class);
        code = mock(BaseCodeOperation.class);
        session = mock(AgentSessionApi.class);
        when(session.getSessionId()).thenReturn("environment-test");
        when(sandbox.getMode()).thenReturn(OperationMode.SANDBOX);
        when(sandbox.code()).thenReturn(code);
        when(code.executeCode(anyString(), eq("python"), eq(30), anyMap(), anyMap())).thenAnswer(invocation -> {
            environments.add(Map.copyOf(invocation.getArgument(3)));
            return new ExecuteCodeResult(0, "", ExecuteCodeData.builder().exitCode(0).stdout("{\"allow\":true}")
                    .build());
        });
    }

    @Test
    void onlyAuthorizedPhaseReceivesFreshValuesNoMutatingScriptInput(CapturedOutput output) {
        var contexts = new ArrayList<ScriptEnvironmentContext>();
        var value = new AtomicReference<>("PRIVATE_FIRST");
        var runner = new SandboxScriptRunner(sandbox, 30, context -> {
            contexts.add(context);
            return Map.of("SERVICE_TOKEN", value.get());
        });
        var bindings = new ScriptEnvironmentBindings(null, Map.of("SERVICE_TOKEN", binding(true),
                "SERVICE_BACKUP", binding(false)));
        var input = Map.<String, Object>of("arguments", Map.of("value", "business-input"));
        runner.run(session, "source", input, bindings.context("refine", Stage.BEFORE_SCRIPT));
        runner.run(session, "source", input, bindings.context("refine", Stage.RESULT_SCRIPT));
        value.set("PRIVATE_SECOND");
        runner.run(session, "source", input, bindings.context("refine", Stage.RESULT_SCRIPT));
        runner.run(session, "source", input, new ScriptEnvironmentContext("other", Stage.RESULT_SCRIPT, Map.of()));
        assertThat(contexts).hasSize(2).allSatisfy(context -> {
            assertThat(context.operation()).isEqualTo("refine");
            assertThat(context.stage()).isEqualTo(Stage.RESULT_SCRIPT);
        });
        assertThat(environments.get(0)).containsOnlyKeys("SKILL_INPUT", "PYTHONIOENCODING");
        assertThat(environments.get(1)).containsEntry("SERVICE_TOKEN", "PRIVATE_FIRST")
                .doesNotContainKey("SERVICE_BACKUP");
        assertThat(environments.get(2)).containsEntry("SERVICE_TOKEN", "PRIVATE_SECOND");
        assertThat(environments.get(3)).containsOnlyKeys("SKILL_INPUT", "PYTHONIOENCODING");
        assertThat(environments).allSatisfy(environment -> assertThat(environment.get("SKILL_INPUT"))
                .doesNotContain("PRIVATE", "SERVICE_TOKEN"));
        assertThat(input).containsOnlyKeys("arguments");
        assertThat(output).doesNotContain("PRIVATE_FIRST", "PRIVATE_SECOND");
    }

    @Test
    void missingNeededBindingFailsBeforeSandboxAndNamesOnlyTheVariable(CapturedOutput output) {
        var runner = new SandboxScriptRunner(sandbox, 30, context -> Map.of());
        assertThatThrownBy(() -> runner.run(session, "source", Map.of(), context()))
                .hasMessage("缺少必需脚本环境变量: SERVICE_TOKEN");
        verify(code, never()).executeCode(anyString(), anyString(), eq(30), anyMap(), anyMap());
        assertThat(output).contains("stage=prepare_environment", "reason=required_missing", "variable=SERVICE_TOKEN")
                .doesNotContain("private.config.token");
    }

    @Test
    void rejectsInvalidProviderValuesAndHidesSecrets(CapturedOutput output) {
        List<ScriptEnvironmentProvider> providers = List.of(
                context -> {
                    throw new IllegalArgumentException("PRIVATE_EXCEPTION_DETAIL");
                },
                context -> {
                    throw new SecurityException("PRIVATE_PROVIDER_DETAIL");
                },
                context -> null,
                context -> {
                    var values = new HashMap<String, String>();
                            values.put("SERVICE_TOKEN", null);
                            return values;
                },
                context -> Map.of("SERVICE_TOKEN", "PRIVATE_VALUE", "OTHER_TOKEN", "PRIVATE_OTHER"),
                context -> Map.of("SKILL_INPUT", "PRIVATE_OVERRIDE"),
                context -> Map.of("SERVICE_TOKEN", " "),
                context -> Map.of("SERVICE_TOKEN", "invalid\0PRIVATE_VALUE"),
                context -> Map.of("SERVICE_TOKEN", "x".repeat(16385)));
        for (var provider : providers) {
            var runner = new SandboxScriptRunner(sandbox, 30, provider);
            assertThatThrownBy(() -> runner.run(session, "source", Map.of(), context()))
                    .isInstanceOf(IllegalStateException.class).hasNoCause().hasMessageNotContaining("PRIVATE");
        }
        verify(code, never()).executeCode(anyString(), anyString(), eq(30), anyMap(), anyMap());
        assertThat(output).doesNotContain("PRIVATE");
    }

    @Test
    void authorizationRejectsProcessOverridesAndMutableBindings() {
        for (String name : List.of("SKILL_INPUT", "PYTHONIOENCODING", "PYTHONPATH", "PATH", "LD_PRELOAD",
                "DYLD_INSERT_LIBRARIES", "bad-name")) {
            assertThatThrownBy(() -> new ScriptEnvironmentBindings(null, Map.of(name, binding(true))))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new ScriptEnvironmentBinding("${SECRET}", true))
                .isInstanceOf(IllegalArgumentException.class);
        var values = new HashMap<>(Map.of("SERVICE_TOKEN", binding(true)));
        var context = new ScriptEnvironmentContext("refine", Stage.RESULT_SCRIPT, values);
        values.clear();
        assertThat(context.bindings()).containsKey("SERVICE_TOKEN");
        assertThatThrownBy(() -> context.bindings().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void customRunnerMustOptInRatherThanSilentlyIgnoringBindings() {
        SkillScriptRunner custom = (scope, source, input) -> Map.of("allow", true);
        assertThat(custom.run(session, "source", Map.of(), new ScriptEnvironmentContext("read", Stage.RESULT_SCRIPT,
                Map.of())))
                .containsEntry("allow", true);
        assertThatThrownBy(() -> custom.run(session, "source", Map.of(), context()))
                .hasMessage("当前脚本执行器不支持环境变量绑定");
    }

    private static ScriptEnvironmentBinding binding(boolean required) {
        return new ScriptEnvironmentBinding("private.config.token", required);
    }

    private static ScriptEnvironmentContext context() {
        return new ScriptEnvironmentContext("refine", Stage.RESULT_SCRIPT, Map.of("SERVICE_TOKEN", binding(true)));
    }
}
