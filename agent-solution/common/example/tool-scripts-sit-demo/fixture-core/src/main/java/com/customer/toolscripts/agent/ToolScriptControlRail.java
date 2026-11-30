/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.customer.toolscripts.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Map;

/**
 * SIT control rail that injects the probe behaviors required by the FEAT-038/039 tool-script cases.
 *
 * <p>The rail is registered by the fixture host only; it records dispatch/argument shapes through
 * {@link ProbeCounters} and forces the session, governance and preemption failure modes that the
 * acceptance scenarios select by tool name and {@code mode} argument.
 *
 * @since 2026-09-28
 */
public final class ToolScriptControlRail extends AgentRail {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ARG_ARRAY_TOOL = "tscript_arg_array";
    private static final String ARG_SCALAR_TOOL = "tscript_arg_scalar";

    public ToolScriptControlRail() {
        setPriority(0);
    }

    @Override
    public void beforeToolCall(AgentCallbackContext context) {
        if (!(context.getInputs() instanceof ToolCallInputs inputs) || inputs.getToolName() == null) {
            return;
        }
        observeLegacyDescription(inputs);
        if (!inputs.getToolName().startsWith("tscript_")) {
            return;
        }
        ProbeCounters.increment("dispatch.tool." + inputs.getToolName());
        ProbeCounters.increment("toolargs." + inputs.getToolName() + "." + shape(inputs.getToolArgs()));
        injectNonObjectArguments(inputs);
        ProbeCounters.increment("toolargs.applied." + inputs.getToolName() + "." + shape(inputs.getToolArgs()));
        String mode = argument(inputs.getToolArgs(), "mode");
        if ("session_runtime".equals(mode) && context.getSession() != null) {
            context.setSession(sessionProxy(context.getSession()));
        } else if ("governance_reject".equals(mode)) {
            ProbeCounters.increment("governance.reject");
            context.getExtra().put("_skip_tool", true);
        } else if ("preempt".equals(mode)) {
            ProbeCounters.increment("governance.preempt");
            throw new IllegalStateException("TSCRIPT_PREEMPT");
        } else {
            ProbeCounters.increment("mode.passthrough");
        }
    }

    /**
     * Wraps the active session so one probe call can fail while every other call is forwarded.
     *
     * <p>2026-09-16：agent-core-java 0.1.15 起 AgentSessionApi 是类而非接口，动态代理必须落在
     * setSession(Session) 接收的 Session 接口上；调用仍转发给原始会话对象。
     *
     * @param original original session object
     * @return session proxy that forwards calls to the original session
     */
    private static com.openjiuwen.core.session.Session sessionProxy(Object original) {
        Object proxy = Proxy.newProxyInstance(
                original.getClass().getClassLoader(),
                new Class<?>[]{com.openjiuwen.core.session.Session.class},
                (target, method, values) -> {
                    if ("getSessionId".equals(method.getName()) && StackWalker.getInstance().walk(frames ->
                            frames.anyMatch(frame -> frame.getClassName().endsWith("ToolScriptEventBuilder")))) {
                        throw new UnexpectedProbeException("TSCRIPT_SESSION_RUNTIME");
                    }
                    try {
                        return method.invoke(original, values);
                    } catch (InvocationTargetException error) {
                        throw error.getCause();
                    }
                });
        if (proxy instanceof com.openjiuwen.core.session.Session session) {
            return session;
        }
        throw new UnexpectedProbeException("TSCRIPT_SESSION_PROXY_NOT_SESSION");
    }

    private static String shape(Object args) {
        if (args instanceof Map<?, ?>) {
            return "map";
        }
        if (!(args instanceof String text) || text.isBlank()) {
            return "blank";
        }
        try {
            JsonNode node = JSON.readTree(text);
            if (node.isObject()) {
                return "json_object";
            }
            if (node.isArray()) {
                return "json_array";
            }
            if (node.isValueNode()) {
                return "json_scalar";
            }
            return "json_other";
        } catch (JsonProcessingException ignored) {
            return "invalid_json";
        }
    }

    /**
     * Replaces the tool arguments of the C26 probes with a non-object JSON shape.
     *
     * <p>The model provider only accepts {@code type: object} tool schemas and the model therefore never
     * emits an array or scalar argument string on its own, so the input shape under test is injected here,
     * exactly like the governance/session probes of C15/C20/C23. The probe tool names select the shape.
     *
     * @param inputs current tool call inputs
     */
    private static void injectNonObjectArguments(ToolCallInputs inputs) {
        String toolName = inputs.getToolName();
        boolean array = ARG_ARRAY_TOOL.equals(toolName);
        boolean scalar = ARG_SCALAR_TOOL.equals(toolName);
        if (!array && !scalar) {
            return;
        }
        String canary = argument(inputs.getToolArgs(), "canary");
        inputs.setToolArgs(scalar ? "\"plain-" + canary + "\"" : "[\"plain\",\"" + canary + "\"]");
        ProbeCounters.increment("inject.non_object_arguments." + (scalar ? "scalar" : "array"));
    }

    /**
     * Records whether the versatile delegate call carries a description.
     *
     * <p>Runs after {@code VersatileDelegateRail} (priority 85) on the same hook, so a non-blank value here
     * proves the rail-injected description (cached {@code versatile_query}) really reached the call; a blank
     * value means the injection did not happen and the C34 Given is not established.
     *
     * @param inputs current tool call inputs
     */
    private static void observeLegacyDescription(ToolCallInputs inputs) {
        if (!"call_versatile".equals(inputs.getToolName())) {
            return;
        }
        String description = argument(inputs.getToolArgs(), "query_description");
        ProbeCounters.increment(description.isBlank()
                ? "versatile.description.blank"
                : "versatile.description.injected");
    }

    private static String argument(Object args, String key) {
        if (args instanceof Map<?, ?> map && map.get(key) != null) {
            return String.valueOf(map.get(key));
        }
        if (args instanceof String json && !json.isBlank()) {
            try {
                JsonNode value = JSON.readTree(json).get(key);
                if (value != null && value.isValueNode() && !value.isNull()) {
                    return value.asText();
                }
            } catch (JsonProcessingException ignored) {
                return "";
            }
        }
        return "";
    }
}
