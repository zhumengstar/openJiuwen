/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.skill;

import com.moaagent.agent.skill.environment.ScriptEnvironmentContext;
import com.moaagent.agent.skill.environment.ScriptEnvironmentProvider;
import com.moaagent.agent.support.Json;
import com.openjiuwen.core.common.logging.LoggingUtils;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.SessionContextHolder;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.result.ExecuteCodeResult;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 校验并注入操作级环境变量，在沙箱执行脚本并解析结构化输出。
 *
 * @since 0.1.0
 */
public final class SandboxScriptRunner implements SkillScriptRunner {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(SandboxScriptRunner.class);

    private final SysOperation sandbox;
    private final Supplier<SysOperation> sandboxFactory;
    private final int timeout;
    private final ScriptEnvironmentProvider environmentProvider;

    public SandboxScriptRunner(SysOperation sandbox, int timeout) {
        this(sandbox, timeout, context -> Map.of());
    }

    public SandboxScriptRunner(SysOperation sandbox, int timeout, ScriptEnvironmentProvider environmentProvider) {
        if (sandbox.getMode() != OperationMode.SANDBOX) {
            throw new IllegalArgumentException("禁止本机执行 Skill 脚本");
        }
        this.sandbox = sandbox;
        this.sandboxFactory = null;
        this.timeout = timeout;
        this.environmentProvider = java.util.Objects.requireNonNull(environmentProvider);
    }

    /**
     * Creates a runner whose sandbox operation is rebuilt for each invocation.
     *
     * <p>The Java core caches a gateway client inside a {@link SysOperation}. A
     * single cached operation would therefore pin the first SESSION isolation
     * key when multiple MOA sessions use the same agent. The factory keeps the
     * gateway cache key session-scoped while jiuwenbox owns the actual sandbox
     * id.</p>
     *
     * @param sandboxFactory factory that creates a sandbox operation for each invocation
     * @param timeout script execution timeout in seconds
     * @param environmentProvider provider of authorized script environment variables
     */
    public SandboxScriptRunner(Supplier<SysOperation> sandboxFactory, int timeout,
            ScriptEnvironmentProvider environmentProvider) {
        this.sandbox = null;
        this.sandboxFactory = java.util.Objects.requireNonNull(sandboxFactory);
        this.timeout = timeout;
        this.environmentProvider = java.util.Objects.requireNonNull(environmentProvider);
    }

    @Override
    public Map<String, Object> run(AgentSessionApi session, String source, Map<String, Object> input) {
        return run(session, source, input, new ScriptEnvironmentContext("standalone", ScriptEnvironmentContext
                .Stage.RESULT_SCRIPT, Map.of()));
    }

    @Override
    public Map<String, Object> run(AgentSessionApi session, String source, Map<String, Object> input,
            ScriptEnvironmentContext context) {
        SysOperation currentSandbox = sandboxFactory == null ? sandbox : sandboxFactory.get();
        if (currentSandbox == null || currentSandbox.getMode() != OperationMode.SANDBOX) {
            throw new IllegalStateException("禁止本机执行 Skill 脚本");
        }
        Object previous = SessionContextHolder.getCurrentSession();
        // agent-core 0.1.17 resolves SESSION sandbox isolation from LoggingUtils,
        // while the MOA session is carried by SessionContextHolder. Keep both
        // contexts aligned for the duration of the synchronous sandbox call.
        String previousLoggingSession = LoggingUtils.getSessionId();
        SessionContextHolder.setCurrentSession(session);
        LoggingUtils.setSessionId(session.getSessionId());
        String stage = "prepare_environment";
        long started = System.nanoTime();
        try {
            Map<String, String> environment = resolveEnvironment(context);
            environment.put("SKILL_INPUT", Json.write(input));
            environment.put("PYTHONIOENCODING", "utf-8");
            stage = "execute";
            var result = currentSandbox.code().executeCode(source, "python", timeout,
                    Map.copyOf(environment), Map.of());
            validateSandboxResult(session, result);
            stage = "validate_output";
            String output = result.getData().getStdout();
            if (output == null || output.length() > 65536) {
                throw new IllegalStateException("脚本输出缺失或超限");
            }
            stage = "parse_output";
            return SkillSchema.object(Json.MAPPER.readerFor(Object.class)
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                            .readValue(output));
        } catch (java.io.IOException exception) {
            LOG.warn("[SKILL-SANDBOX] session={} stage={} errorType={}", session.getSessionId(), stage, exception
                    .getClass().getSimpleName());
            throw new IllegalStateException("脚本输出必须是单个 JSON 对象", exception);
        } catch (RuntimeException exception) {
            LOG.warn("[SKILL-SANDBOX] session={} operation={} scriptStage={} stage={} errorType={}",
                    session.getSessionId(), context.operation(), context.stage(), stage, exception.getClass()
                            .getSimpleName());
            throw exception;
        } finally {
            LOG.debug("[SKILL-SANDBOX] session={} stage={} elapsedMs={}", session.getSessionId(), stage,
                    java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            SessionContextHolder.setCurrentSession(previous);
            LoggingUtils.setSessionId(previousLoggingSession);
        }
    }

    private void validateSandboxResult(AgentSessionApi session, ExecuteCodeResult result) {
        LOG.info(("[SKILL-SANDBOX] session={} stage=execute gatewayCode={} exitCode={} "
                + "stdoutLength={} stderrLength={}"),
                session.getSessionId(), result == null ? null : result.getCode(),
                result == null || result.getData() == null ? null : result.getData().getExitCode(),
                result == null || result.getData() == null || result.getData().getStdout() == null ? -1
                        : result.getData().getStdout().length(),
                result == null || result.getData() == null || result.getData().getStderr() == null ? -1
                        : result.getData().getStderr().length());
        if (result == null || result.getCode() != 0 || result.getData() == null
                || !Integer.valueOf(0).equals(result.getData().getExitCode())) {
            throw new IllegalStateException("Skill 沙箱执行失败");
        }
    }

    private Map<String, String> resolveEnvironment(ScriptEnvironmentContext context) {
        if (context.bindings().isEmpty()) {
            return new LinkedHashMap<>();
        }
        Map<String, String> values;
        try {
            values = Map.copyOf(environmentProvider.resolve(context));
        } catch (IllegalArgumentException | NullPointerException exception) {
            throw new IllegalStateException("脚本环境配置解析失败");
        } catch (RuntimeException exception) {
            throw new IllegalStateException("脚本环境配置解析失败");
        }
        if (!context.bindings().keySet().containsAll(values.keySet())) {
            throw new IllegalStateException("脚本环境配置提供器返回未授权变量");
        }
        Map<String, String> environment = new LinkedHashMap<>();
        context.bindings().forEach((name, binding) -> {
            String value = values.get(name);
            if (value == null || value.isBlank()) {
                if (binding.required()) {
                    LOG.warn("[SKILL-ENV] operation={} scriptStage={} reason=required_missing variable={}",
                            context.operation(), context.stage(), name);
                    throw new IllegalStateException("缺少必需脚本环境变量: " + name);
                }
                return;
            }
            if (value.length() > 16384 || value.indexOf('\0') >= 0) {
                throw new IllegalStateException("脚本环境变量值无效");
            }
            environment.put(name, value);
        });
        return environment;
    }
}
