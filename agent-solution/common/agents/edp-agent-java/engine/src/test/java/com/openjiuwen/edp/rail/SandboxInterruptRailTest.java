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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.common.exception.StatusCode;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.core.sysop.BaseShellOperation;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.result.ExecuteCmdData;
import com.openjiuwen.core.sysop.result.ExecuteCmdResult;
import com.openjiuwen.core.sysop.sandbox.SandboxClient;
import com.openjiuwen.core.sysop.sandbox.SandboxShellOperation;
import com.openjiuwen.edp.config.SandboxConfig;
import com.openjiuwen.edp.config.SandboxFallbackPolicy;
import com.openjiuwen.edp.sandbox.SandboxWorkspaceRegistry;
import com.openjiuwen.harness.rails.interrupt.ApproveResult;
import com.openjiuwen.harness.rails.interrupt.InterruptDecision;
import com.openjiuwen.harness.rails.interrupt.RejectResult;
import com.openjiuwen.service.adapters.common.external.ExternalSvcAdapterErrorCode;
import com.openjiuwen.service.adapters.common.external.ExternalSvcAdapterException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 沙箱中断 Rail 策略收口单元测试。
 *
 * <p>验证 fail 拒绝（工具结果形态、loop 不中断）、local-execute 放行、
 * direct 路径 BaseError 与 governed ExternalSvcAdapterException 异常面、
 * 参数序列化错误显式拒绝（不进降级策略）、
 * exitCode≠0 两策略语义、unhealthy 前置检查与归属 ThreadLocal 生命周期。</p>
 */
class SandboxInterruptRailTest {
    private static final String INSTANCE = "default";

    private final SysOperation sysOp = mock(SysOperation.class);

    private final BaseShellOperation shellOp = mock(BaseShellOperation.class);

    private final SandboxClient decoratedClient = mock(SandboxClient.class);

    private final SandboxShellOperation decoratedShell = mock(SandboxShellOperation.class);

    private final SandboxWorkspaceRegistry registry = mock(SandboxWorkspaceRegistry.class);

    private final SandboxConfig config = new SandboxConfig();

    @BeforeEach
    void setUp() {
        when(sysOp.getMode()).thenReturn(OperationMode.SANDBOX);
        when(sysOp.shell()).thenReturn(shellOp);
        when(registry.isUnhealthy(INSTANCE)).thenReturn(false);
    }

    private SandboxInterruptRail rail(SandboxFallbackPolicy policy) {
        return new SandboxInterruptRail(sysOp, config, null, null, policy, registry, INSTANCE);
    }

    private AgentCallbackContext ctx(String scriptCommand) {
        Map<String, Object> args = new HashMap<>();
        if (scriptCommand != null) {
            args.put("script_command", scriptCommand);
        }
        ToolCall call = ToolCall.builder().id("c1").name("call_mcp").build();
        ToolCallInputs fixtureTool2 = new ToolCallInputs();
        fixtureTool2.setToolCall(call);
        fixtureTool2.setToolName("call_mcp");
        fixtureTool2.setToolArgs(args);
        return AgentCallbackContext.builder().extra(new HashMap<>())
                .inputs(fixtureTool2).build();
    }

    /**
     * 构造带 script_params 的回调上下文（供参数序列化失败用例）。
     *
     * @param scriptCommand the script command
     * @param scriptParams the script params map
     * @return the callback context with the given tool args
     */
    private AgentCallbackContext ctxWithParams(String scriptCommand, Map<String, Object> scriptParams) {
        Map<String, Object> args = new HashMap<>();
        args.put("script_command", scriptCommand);
        args.put("script_params", scriptParams);
        ToolCall call = ToolCall.builder().id("c1").name("call_mcp").build();
        ToolCallInputs fixtureTool1 = new ToolCallInputs();
        fixtureTool1.setToolCall(call);
        fixtureTool1.setToolName("call_mcp");
        fixtureTool1.setToolArgs(args);
        return AgentCallbackContext.builder().extra(new HashMap<>())
                .inputs(fixtureTool1).build();
    }

    /**
     * 序列化时 getter 抛异常的测试 bean（触发 JsonProcessingException）。
     */
    static class BrokenParamsBean {
        /**
         * Gets the value.
         *
         * @return never returns normally
         * @throws IllegalStateException always thrown to break serialization
         */
        public String getValue() {
            throw new IllegalStateException("boom");
        }
    }

    private ExecuteCmdResult cmdResult(int exitCode, String stdout) {
        return new ExecuteCmdResult(0, "ok",
                ExecuteCmdData.builder().exitCode(exitCode).stdout(stdout).stderr("").build());
    }

    private Map<String, Object> toolResultOf(InterruptDecision decision) {
        RejectResult reject = assertInstanceOf(RejectResult.class, decision);
        return assertInstanceOf(Map.class, reject.toolResult());
    }

    @Test
    void directPathBaseError_failPolicy_rejectsWithToolResultShape() {
        when(shellOp.executeCmd(anyString(), anyString(), anyInt(), any(), any()))
                .thenThrow(new BaseError(StatusCode.ERROR, "jiuwenbox down", null, null));
        SandboxInterruptRail rail = rail(SandboxFallbackPolicy.FAIL);
        AgentCallbackContext context = ctx("run.sh");
        ToolCall call = ToolCall.class.cast(assertInstanceOf(ToolCallInputs.class, context.getInputs()).getToolCall());
        InterruptDecision decision = assertDoesNotThrow(() -> rail.resolveInterrupt(context, call, null));
        Map<String, Object> result = toolResultOf(decision);
        assertEquals("failed", result.get("status"));
        assertEquals("sandbox unavailable: jiuwenbox down", result.get("mcp_error"));
    }

    @Test
    void directPathBaseError_localExecutePolicy_approvesLocalFallback() {
        when(shellOp.executeCmd(anyString(), anyString(), anyInt(), any(), any()))
                .thenThrow(new BaseError(StatusCode.ERROR, "jiuwenbox down", null, null));
        SandboxInterruptRail rail = rail(SandboxFallbackPolicy.LOCAL_EXECUTE);
        AgentCallbackContext context = ctx("run.sh");
        ToolCall call = ToolCall.class.cast(assertInstanceOf(ToolCallInputs.class, context.getInputs()).getToolCall());
        assertInstanceOf(ApproveResult.class, rail.resolveInterrupt(context, call, null));
    }

    @Test
    void governedAdapterException_failPolicy_rejectsUnavailable() {
        when(decoratedClient.shell()).thenReturn(decoratedShell);
        when(decoratedShell.executeCmd(anyString(), anyString(), anyInt(), any(), any()))
                .thenThrow(new ExternalSvcAdapterException(ExternalSvcAdapterErrorCode.SANDBOX_CIRCUIT_OPEN,
                        "circuit open"));
        SandboxInterruptRail rail = new SandboxInterruptRail(sysOp, config, null, decoratedClient,
                SandboxFallbackPolicy.FAIL, registry, INSTANCE);
        AgentCallbackContext context = ctx("run.sh");
        ToolCall call = ToolCall.class.cast(assertInstanceOf(ToolCallInputs.class, context.getInputs()).getToolCall());
        Map<String, Object> result = toolResultOf(rail.resolveInterrupt(context, call, null));
        assertEquals("failed", result.get("status"));
        assertEquals("sandbox unavailable: EXT_SANDBOX_002 circuit open", result.get("mcp_error"));
    }

    @Test
    void governedAdapterException_localExecutePolicy_approves() {
        when(decoratedClient.shell()).thenReturn(decoratedShell);
        when(decoratedShell.executeCmd(anyString(), anyString(), anyInt(), any(), any()))
                .thenThrow(new ExternalSvcAdapterException(ExternalSvcAdapterErrorCode.SANDBOX_TIMEOUT,
                        "exec timeout"));
        SandboxInterruptRail rail = new SandboxInterruptRail(sysOp, config, null, decoratedClient,
                SandboxFallbackPolicy.LOCAL_EXECUTE, registry, INSTANCE);
        AgentCallbackContext context = ctx("run.sh");
        ToolCall call = ToolCall.class.cast(assertInstanceOf(ToolCallInputs.class, context.getInputs()).getToolCall());
        assertInstanceOf(ApproveResult.class, rail.resolveInterrupt(context, call, null));
    }

    @Test
    void nonZeroExitCode_failPolicy_rejectsFailedResult() {
        when(shellOp.executeCmd(anyString(), anyString(), anyInt(), any(), any()))
                .thenReturn(cmdResult(2, ""));
        SandboxInterruptRail rail = rail(SandboxFallbackPolicy.FAIL);
        AgentCallbackContext context = ctx("run.sh");
        ToolCall call = ToolCall.class.cast(assertInstanceOf(ToolCallInputs.class, context.getInputs()).getToolCall());
        Map<String, Object> result = toolResultOf(rail.resolveInterrupt(context, call, null));
        assertEquals("failed", result.get("status"));
        assertEquals("sandbox exitCode=2, stderr=", result.get("mcp_error"));
    }

    @Test
    void nonZeroExitCode_localExecutePolicy_approvesLocalRerun() {
        when(shellOp.executeCmd(anyString(), anyString(), anyInt(), any(), any()))
                .thenReturn(cmdResult(2, ""));
        SandboxInterruptRail rail = rail(SandboxFallbackPolicy.LOCAL_EXECUTE);
        AgentCallbackContext context = ctx("run.sh");
        ToolCall call = ToolCall.class.cast(assertInstanceOf(ToolCallInputs.class, context.getInputs()).getToolCall());
        assertInstanceOf(ApproveResult.class, rail.resolveInterrupt(context, call, null));
    }

    @Test
    void unhealthyWorkspace_failPolicy_rejectsBeforeExec() {
        when(registry.isUnhealthy(INSTANCE)).thenReturn(true);
        SandboxInterruptRail rail = rail(SandboxFallbackPolicy.FAIL);
        AgentCallbackContext context = ctx("run.sh");
        ToolCall call = ToolCall.class.cast(assertInstanceOf(ToolCallInputs.class, context.getInputs()).getToolCall());
        Map<String, Object> result = toolResultOf(rail.resolveInterrupt(context, call, null));
        assertEquals("failed", result.get("status"));
        verify(shellOp, never()).executeCmd(anyString(), anyString(), anyInt(), any(), any());
    }

    @Test
    void unhealthyWorkspace_localExecutePolicy_approves() {
        when(registry.isUnhealthy(INSTANCE)).thenReturn(true);
        SandboxInterruptRail rail = rail(SandboxFallbackPolicy.LOCAL_EXECUTE);
        AgentCallbackContext context = ctx("run.sh");
        ToolCall call = ToolCall.class.cast(assertInstanceOf(ToolCallInputs.class, context.getInputs()).getToolCall());
        assertInstanceOf(ApproveResult.class, rail.resolveInterrupt(context, call, null));
        verify(shellOp, never()).executeCmd(anyString(), anyString(), anyInt(), any(), any());
    }

    @Test
    void healthyWorkspace_executesInSandboxWithAttributionLifecycle() {
        SandboxWorkspaceRegistry realRegistry = new SandboxWorkspaceRegistry();
        AtomicReference<String> attributionDuringExec = new AtomicReference<>();
        when(shellOp.executeCmd(anyString(), anyString(), anyInt(), any(), any())).thenAnswer(invocation -> {
            attributionDuringExec.set(realRegistry.currentAttribution());
            return cmdResult(0, "{\"result_key\":\"products\",\"products\":[1]}");
        });
        SandboxInterruptRail rail = new SandboxInterruptRail(sysOp, config, null, null,
                SandboxFallbackPolicy.FAIL, realRegistry, INSTANCE);
        AgentCallbackContext context = ctx("run.sh");
        ToolCall call = ToolCall.class.cast(assertInstanceOf(ToolCallInputs.class, context.getInputs()).getToolCall());
        Map<String, Object> result = toolResultOf(rail.resolveInterrupt(context, call, null));
        assertEquals("products", result.get("result_key"));
        assertEquals(INSTANCE, attributionDuringExec.get());
        assertNull(realRegistry.currentAttribution());
    }

    @Test
    void blankScriptCommand_approvesWithoutSandboxExec() {
        SandboxInterruptRail rail = rail(SandboxFallbackPolicy.FAIL);
        AgentCallbackContext context = ctx("");
        ToolCall call = ToolCall.class.cast(assertInstanceOf(ToolCallInputs.class, context.getInputs()).getToolCall());
        assertInstanceOf(ApproveResult.class, rail.resolveInterrupt(context, call, null));
        verify(shellOp, never()).executeCmd(anyString(), anyString(), anyInt(), any(), any());
    }

    @Test
    void injectedScriptCommand_rejectsWithoutSandboxExecUnderBothPolicies() {
        for (SandboxFallbackPolicy policy : SandboxFallbackPolicy.values()) {
            SandboxInterruptRail rail = rail(policy);
            for (String command : new String[] {"python skill.py; echo injected", "/bin/sh -c id"}) {
                AgentCallbackContext context = ctx(command);
                ToolCall call = ToolCall.class.cast(
                        assertInstanceOf(ToolCallInputs.class, context.getInputs()).getToolCall());
                Map<String, Object> result = toolResultOf(rail.resolveInterrupt(context, call, null));
                assertEquals("failed", result.get("status"));
            }
        }
        verify(shellOp, never()).executeCmd(anyString(), anyString(), anyInt(), any(), any());
    }

    @Test
    void localMode_approves() {
        when(sysOp.getMode()).thenReturn(OperationMode.LOCAL);
        SandboxInterruptRail rail = rail(SandboxFallbackPolicy.FAIL);
        AgentCallbackContext context = ctx("run.sh");
        ToolCall call = ToolCall.class.cast(assertInstanceOf(ToolCallInputs.class, context.getInputs()).getToolCall());
        assertInstanceOf(ApproveResult.class, rail.resolveInterrupt(context, call, null));
    }

    @Test
    void serializationError_localExecutePolicy_rejectsExplicitError() {
        Map<String, Object> params = new HashMap<>();
        params.put("broken", new BrokenParamsBean());
        SandboxInterruptRail rail = rail(SandboxFallbackPolicy.LOCAL_EXECUTE);
        AgentCallbackContext context = ctxWithParams("run.sh", params);
        ToolCall call = ToolCall.class.cast(assertInstanceOf(ToolCallInputs.class, context.getInputs()).getToolCall());
        Map<String, Object> result = toolResultOf(rail.resolveInterrupt(context, call, null));
        assertEquals("failed", result.get("status"));
        String mcpError = assertInstanceOf(String.class, result.get("mcp_error"));
        assertTrue(mcpError.startsWith("script params serialization error"));
        verify(shellOp, never()).executeCmd(anyString(), anyString(), anyInt(), any(), any());
    }

    @Test
    void nullPolicy_treatedAsFail() {
        when(shellOp.executeCmd(anyString(), anyString(), anyInt(), any(), any()))
                .thenThrow(new BaseError(StatusCode.ERROR, "jiuwenbox down", null, null));
        SandboxInterruptRail rail = new SandboxInterruptRail(sysOp, config, null, null, null, registry, INSTANCE);
        AgentCallbackContext context = ctx("run.sh");
        ToolCall call = ToolCall.class.cast(assertInstanceOf(ToolCallInputs.class, context.getInputs()).getToolCall());
        Map<String, Object> result = toolResultOf(rail.resolveInterrupt(context, call, null));
        assertEquals("failed", result.get("status"));
    }
}
