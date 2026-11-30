/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.rail;

import com.openjiuwen.edp.config.SandboxConfig;
import com.openjiuwen.edp.config.SandboxFallbackPolicy;
import com.openjiuwen.edp.sandbox.SandboxWorkspaceRegistry;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.SessionContextHolder;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.result.ExecuteCmdResult;
import com.openjiuwen.core.sysop.sandbox.ContainerManager;
import com.openjiuwen.core.sysop.sandbox.SandboxClient;
import com.openjiuwen.core.sysop.sandbox.SandboxOperationSupport;
import com.openjiuwen.harness.rails.interrupt.BaseInterruptRail;
import com.openjiuwen.harness.rails.interrupt.InterruptDecision;
import com.openjiuwen.service.adapters.common.external.ExternalSvcAdapterException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 沙箱中断委派 Rail -- 基于 BaseInterruptRail 的中断模式实现沙箱双路径路由。
 *
 * <p>工作模式：</p>
 * <ul>
 *     <li>SANDBOX 模式：intercept → 沙箱委派执行 → reject(result) 注回结果</li>
 *     <li>LOCAL 模式：approve() → 放行到原始工具执行（McpInterruptRail ProcessBuilder）</li>
 * </ul>
 *
 * <p>与 RemoteA2aInterruptRail 的"拦截→委派→reject注回"模式完全一致。</p>
 *
 * @since 2024-01-01
 *
 */

public class SandboxInterruptRail extends BaseInterruptRail {
    private static final Logger LOGGER = LoggerFactory.getLogger(SandboxInterruptRail.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    /**
     * 拦截 call_mcp 工具调用。
     *
     * @param "call_mcp" the "call_mcp" value
     * @return the result
     */
    private static final Set<String> TARGET_TOOLS = Set.of("call_mcp");

    private final SysOperation sysOp;
    private final SandboxConfig sandboxConfig;
    private final SandboxGatewayConfig gatewayConfig;

    /**
     * 会话级沙箱容器管理器（可为 null，仅 containerScope=SESSION 时使用）
     */
    private final ContainerManager containerManager;

    /**
     * 治理装饰 SandboxClient（需求2路径，可为 null）。非 null 时优先使用其 shell() 以获得熔断/重试/审计。
     */
    private final SandboxClient decoratedClient;

    /**
     * 统一沙箱降级策略（可为 null，null 视为 FAIL 缺省语义）。
     */
    private final SandboxFallbackPolicy fallbackPolicy;

    /**
     * 工作区注册表（可为 null，null 时跳过前置检查与归属 ThreadLocal）。
     */
    private final SandboxWorkspaceRegistry workspaceRegistry;

    /**
     * 实例名（前置检查与归属 ThreadLocal 用；空时归一为默认实例名）。
     */
    private final String instanceName;

    /**
     * Constructs a sandbox interrupt rail (legacy 3-arg, policy defaults to FAIL).
     *
     * @param sysOp the sys operation facade
     * @param config the sandbox config
     * @param gatewayConfig the sandbox gateway config
     */
    public SandboxInterruptRail(SysOperation sysOp, SandboxConfig config, SandboxGatewayConfig gatewayConfig) {
        this(sysOp, config, gatewayConfig, null, null);
    }

    /**
     * Constructs a sandbox interrupt rail (legacy 4-arg, policy defaults to FAIL).
     *
     * @param sysOp the sys operation facade
     * @param config the sandbox config
     * @param gatewayConfig the sandbox gateway config
     * @param decoratedClient the decorated sandbox client
     */
    public SandboxInterruptRail(SysOperation sysOp, SandboxConfig config, SandboxGatewayConfig gatewayConfig,
            SandboxClient decoratedClient) {
        this(sysOp, config, gatewayConfig, null, decoratedClient);
    }

    /**
     * Constructs a sandbox interrupt rail (legacy 5-arg, policy defaults to FAIL).
     *
     * @param sysOp the sys operation facade
     * @param config the sandbox config
     * @param gatewayConfig the sandbox gateway config
     * @param containerManager the session-scoped container manager
     * @param decoratedClient the decorated sandbox client
     */
    public SandboxInterruptRail(SysOperation sysOp, SandboxConfig config, SandboxGatewayConfig gatewayConfig,
            ContainerManager containerManager, SandboxClient decoratedClient) {
        this(sysOp, config, gatewayConfig, containerManager, decoratedClient, null, null, null);
    }

    /**
     * Constructs a sandbox interrupt rail (policy-aware 7-arg).
     *
     * @param sysOp the sys operation facade
     * @param config the sandbox config
     * @param gatewayConfig the sandbox gateway config
     * @param decoratedClient the decorated sandbox client
     * @param fallbackPolicy the unified fallback policy (null treated as FAIL)
     * @param workspaceRegistry the workspace registry (null skips health precheck)
     * @param instanceName the owning instance name (null normalized to default)
     */
    public SandboxInterruptRail(SysOperation sysOp, SandboxConfig config, SandboxGatewayConfig gatewayConfig,
            SandboxClient decoratedClient, SandboxFallbackPolicy fallbackPolicy,
            SandboxWorkspaceRegistry workspaceRegistry, String instanceName) {
        this(sysOp, config, gatewayConfig, null, decoratedClient, fallbackPolicy, workspaceRegistry, instanceName);
    }

    /**
     * Constructs a sandbox interrupt rail (full 8-arg).
     *
     * @param sysOp the sys operation facade
     * @param config the sandbox config
     * @param gatewayConfig the sandbox gateway config
     * @param containerManager the session-scoped container manager
     * @param decoratedClient the decorated sandbox client
     * @param fallbackPolicy the unified fallback policy (null treated as FAIL)
     * @param workspaceRegistry the workspace registry (null skips health precheck)
     * @param instanceName the owning instance name (null normalized to default)
     */
    public SandboxInterruptRail(SysOperation sysOp, SandboxConfig config, SandboxGatewayConfig gatewayConfig,
            ContainerManager containerManager, SandboxClient decoratedClient, SandboxFallbackPolicy fallbackPolicy,
            SandboxWorkspaceRegistry workspaceRegistry, String instanceName) {
        super(TARGET_TOOLS);
        this.sysOp = sysOp;
        this.sandboxConfig = config;
        this.gatewayConfig = gatewayConfig;
        this.containerManager = containerManager;
        this.decoratedClient = decoratedClient;
        this.fallbackPolicy = fallbackPolicy;
        this.workspaceRegistry = workspaceRegistry;
        this.instanceName = instanceName != null ? instanceName : SandboxWorkspaceRegistry.DEFAULT_INSTANCE_NAME;
    }

    /**
     * 核心中断决策方法 -- BaseInterruptRail 模板方法回调。
     *
     * <p>SANDBOX 模式：在沙箱中执行脚本，reject(sandboxResult) 注回结果。
     * LOCAL 模式：approve() 放行，工具调用继续到 McpInterruptRail。</p>
     *
     * Resolves the interrupt decision for the tool call.
     *
     * @param ctx the ctx value
     * @param toolCall the toolCall value
     * @param userInput the userInput value
     * @return the result
     */
    @Override
    protected InterruptDecision resolveInterrupt(AgentCallbackContext ctx, ToolCall toolCall, Object userInput) {
        if (sysOp.getMode() == OperationMode.SANDBOX) {
            EdpaInvocationEventState.markHandled(ctx);
            // 前置检查：实例工作区未恢复时按统一策略处置（fail 拒绝 / local-execute 放行本地）
            if (workspaceRegistry != null && workspaceRegistry.isUnhealthy(instanceName)) {
                return handleSandboxUnavailable("workspace unhealthy for instance " + instanceName);
            }
            // 会话级隔离：将当前 AgentSessionApi 绑定到线程上下文，
            // 使 SandboxOperationSupport.resolveIsolationKey() 中的 {session_id} 占位符
            // 自动替换为 conversationId，ContainerManager 为每个 conversationId 维护独立 SandboxClient
            Object previousSession = SessionContextHolder.getCurrentSession();
            if (ctx.getSession() != null) {
                SessionContextHolder.setCurrentSession(ctx.getSession());
            }

            try {
                // 归属 ThreadLocal：供 hook 在 after_create/after_recreate 事件回调中归属实例
                if (workspaceRegistry != null) {
                    workspaceRegistry.setAttribution(instanceName);
                }
                try {
                    Map<String, Object> sandboxResult = executeInSandbox(ctx, toolCall);
                    if (!sandboxResult.isEmpty()) {
                        return reject(sandboxResult);
                    }
                    // 空结果：script_command 为空（正常本地路径）或 local-execute 策略降级（事件已产生）
                    return approve();
                } finally {
                    if (workspaceRegistry != null) {
                        workspaceRegistry.clearAttribution();
                    }
                }
            } finally {
                // 恢复原有会话上下文（也可能来自工作流）
                SessionContextHolder.restoreCurrentSession(previousSession);
            }
        }

        // LOCAL 模式：放行到原始工具执行（McpInterruptRail ProcessBuilder 或 LocalShellOperation）
        return approve();
    }

    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        if (!EdpaInvocationEventState.blocked(ctx)) {
            super.beforeToolCall(ctx);
        }
    }

    /**
     * 在沙箱中执行脚本
     *
     * <p>沙箱链路异常（governed 路径 ExternalSvcAdapterException、direct 路径 BaseError）
     * 按统一降级策略处置；空 Map 表示放行本地；参数序列化失败属调用方参数错误，
     * 直接以工具结果形态拒绝，不进降级策略。</p>
     *
     * @param ctx the ctx value
     * @param toolCall the toolCall value
     * @return the result
     */
    private Map<String, Object> executeInSandbox(AgentCallbackContext ctx, ToolCall toolCall) {
        try {
            if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
                return Collections.emptyMap();
            }

            // 1. 从工具参数中提取脚本信息
            Map<String, Object> args = McpInterruptRail.extractScriptArgs(inputs);
            String scriptCommand = String.valueOf(args.getOrDefault("script_command", ""));
            if (scriptCommand.isBlank()) {
                LOGGER.warn("[EDP-SANDBOX] script_command is blank, falling back to local");
                return Collections.emptyMap();
            }
            if (!ScriptCommandSecurity.isAllowed(scriptCommand, "script_command")) {
                return McpInterruptRail.failedResult("script_command failed security validation: "
                        + ScriptCommandSecurity.ALLOWED_FORMAT_HINT);
            }

            Map<String, Object> scriptParams = McpInterruptRail.extractScriptParams(args);
            String argumentsJson;
            try {
                argumentsJson = OBJECT_MAPPER.writeValueAsString(scriptParams);
            } catch (JsonProcessingException e) {
                // 本地参数序列化失败（非沙箱链路故障）：按参数错误显式拒绝，不进降级策略
                LOGGER.warn("[EDP-SANDBOX] Script params serialization failed: {}", e.getMessage());
                return McpInterruptRail.failedResult("script params serialization error: " + e.getMessage());
            }

            // 2. 构建环境变量并执行（SANDBOX模式下保持相对路径 + cwd 机制）
            Map<String, String> env = buildEnvironmentMap(argumentsJson, ctx);
            ExecuteCmdResult result = runInSandbox(scriptCommand, env);

            // 3. 适配结果格式
            return adaptResult(result);
        } catch (ExternalSvcAdapterException e) {
            LOGGER.warn("[EDP-SANDBOX] External adapter error: code={}, message={}", e.getErrorCode(),
                    e.getMessage());
            return sandboxUnavailableOutcome(e.getMessage());
        } catch (BaseError e) {
            LOGGER.warn("[EDP-SANDBOX] Sandbox link error (direct path): {}", e.getMessage());
            return sandboxUnavailableOutcome(e.getMessage());
        }
    }

    /**
     * 在沙箱中执行命令（优先治理装饰 client）。
     *
     * @param command the script command
     * @param env the environment variables
     * @return the execution result
     */
    private ExecuteCmdResult runInSandbox(String command, Map<String, String> env) {
        String sandboxCwd = sandboxConfig.getSkillDeployPath();
        int timeout = sandboxConfig.getExecTimeoutSeconds();
        LOGGER.info("[EDP-SANDBOX] Executing in sandbox: command={}, cwd={}, governed={}", command, sandboxCwd,
                decoratedClient != null);
        if (decoratedClient != null) {
            return decoratedClient.shell().executeCmd(command, sandboxCwd, timeout, env, null);
        }
        return sysOp.shell().executeCmd(command, sandboxCwd, timeout, env, null);
    }

    /**
     * 沙箱不可用时的统一处置。
     *
     * <p>fail 策略：以工具执行结果形态返回沙箱不可用错误（reject，loop 不中断）；
     * local-execute 策略：返回空 Map 放行本地执行并产生降级事件。</p>
     *
     * @param reason the unavailability reason
     * @return fail 时为不可用错误结果 Map，local-execute 时为空 Map
     */
    private Map<String, Object> sandboxUnavailableOutcome(String reason) {
        if (fallbackPolicy == SandboxFallbackPolicy.LOCAL_EXECUTE) {
            LOGGER.warn("[EDP-SANDBOX-FALLBACK] instance={}, executedOn=local, reason={}", instanceName, reason);
            return Collections.emptyMap();
        }
        LOGGER.warn("[EDP-SANDBOX-FALLBACK-DENIED] instance={}, executedOn=none, reason={}", instanceName, reason);
        return McpInterruptRail.failedResult("sandbox unavailable: " + reason);
    }

    /**
     * 前置检查失败时的决策转换。
     *
     * @param reason the unavailability reason
     * @return fail 时 reject 不可用结果，local-execute 时 approve 放行本地
     */
    private InterruptDecision handleSandboxUnavailable(String reason) {
        Map<String, Object> outcome = sandboxUnavailableOutcome(reason);
        if (outcome.isEmpty()) {
            return approve();
        }
        return reject(outcome);
    }

    /**
     * 适配 ExecuteCmdResult → Map<String, Object>（对齐 McpInterruptRail.parseScriptOutput 格式）
     *
     * @param result the result value
     * @return the result
     */
    private Map<String, Object> adaptResult(ExecuteCmdResult result) {
        if (result == null || result.getData() == null) {
            return McpInterruptRail.failedResult("sandbox returned null result");
        }

        int exitCode = result.getData().getExitCode() != null ? result.getData().getExitCode() : -1;
        String stdout = result.getData().getStdout() != null ? result.getData().getStdout() : "";
        String stderr = result.getData().getStderr() != null ? result.getData().getStderr() : "";

        if (exitCode != 0) {
            LOGGER.warn("[EDP-SANDBOX] Sandbox exitCode={}, stderr={}", exitCode, stderr);
            if (fallbackPolicy == SandboxFallbackPolicy.LOCAL_EXECUTE) {
                // local-execute：沙箱内执行失败放行本地重跑一次 + 降级事件
                LOGGER.warn("[EDP-SANDBOX-FALLBACK] instance={}, executedOn=local, reason=sandbox exitCode={}",
                        instanceName, exitCode);
                return Collections.emptyMap();
            }
            return McpInterruptRail.failedResult("sandbox exitCode=" + exitCode + ", stderr=" + stderr);
        }

        if (stdout.isBlank()) {
            return McpInterruptRail.failedResult("sandbox stdout is empty");
        }

        // 复用 McpInterruptRail.lastJsonLine 逻辑解析最后一行 JSON
        String lastJson = McpInterruptRail.lastJsonLine(stdout);
        if (lastJson == null || lastJson.isBlank()) {
            return McpInterruptRail.failedResult("failed to parse sandbox stdout JSON");
        }

        try {
            Map<String, Object> parsed = OBJECT_MAPPER.readValue(lastJson,
                    new TypeReference<LinkedHashMap<String, Object>>() {
                    });
            parsed.putIfAbsent("result_key", McpInterruptRail.DEFAULT_MCP_PRODUCTS_KEY);
            LOGGER.info("[EDP-SANDBOX] Sandbox result parsed, keys={}", parsed.keySet());
            return parsed;
        } catch (JsonProcessingException e) {
            return McpInterruptRail.failedResult("sandbox JSON parse error: " + e.getMessage());
        }
    }

    /**
     * 构建 SKILL_INPUT + PYTHONIOENCODING + MCP 认证环境变量
     *
     * @param argumentsJson the argumentsJson value
     * @param ctx the ctx value
     * @return the result
     */
    private Map<String, String> buildEnvironmentMap(String argumentsJson, AgentCallbackContext ctx) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("SKILL_INPUT", argumentsJson);
        env.put("PYTHONIOENCODING", "utf-8");
        return env;
    }

    /**
     * 释放会话级沙箱（阶段二新增）。
     *
     * <p>会话结束时调用，释放该 conversationId 对应的沙箱容器。
     * 框架的 ActiveStreamRegistry.awaitDrain() 确保活跃流排空后再调用此方法。</p>
     *
     * @param sessionId 会话 ID（conversationId）
     */
    public void releaseSession(String sessionId) {
        if (containerManager == null || sessionId == null || sessionId.isBlank()) {
            return;
        }
        try {
            // 通过 {session_id} 模板解析出与 resolveInterrupt 中相同的 isolationKey
            String keyTemplate = SandboxOperationSupport.computeIsolationKey(gatewayConfig);
            String isolationKey = SandboxOperationSupport.resolveIsolationKeyTemplate(keyTemplate);

            // 如果 isolationKey 仍包含 {session_id}（无 SessionContextHolder 时），手动替换
            if (isolationKey.contains("{session_id}")) {
                isolationKey = isolationKey.replace("{session_id}", sessionId);
            }
            boolean released = containerManager.release(isolationKey);
            LOGGER.info("[EDP-SANDBOX] Session sandbox released: sessionId={}, isolationKey={}, released={}", sessionId,
                    isolationKey, released);
        } catch (IllegalStateException | IllegalArgumentException e) {
            LOGGER.warn("[EDP-SANDBOX] Failed to release session sandbox: sessionId={}, error={}", sessionId,
                    e.getMessage());
        }
    }
}
