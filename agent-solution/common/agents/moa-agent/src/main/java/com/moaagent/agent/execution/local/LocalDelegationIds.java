/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.execution.local;

import com.openjiuwen.core.session.interaction.InteractionOutput;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.interrupt.ToolCallInterruptRequest;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

/**
 * 生成本地委派标识，隔离不同会话和任务的执行状态。
 *
 * @since 0.1.0
 */
public final class LocalDelegationIds {
    /**
     * 本地委派对外调用标识的前缀。
     */
    public static final String PREFIX = "moa-local-skill--";

    /**
     * 标识本地子智能体中断的上下文字段。
     */
    public static final String LOCAL_CONTEXT = "moa.local_skill";

    /**
     * 子智能体工具调用标识的上下文字段。
     */
    public static final String CHILD_CALL = "moa.local_child_call";

    private LocalDelegationIds() { }

    /**
     * 将子调用标识转换为前端可关联的本地委派标识。
     *
     * @param parentCall 父智能体工具调用标识
     * @param childCall 子智能体工具调用标识
     * @return 将子调用标识转换为前端可关联的本地委派标识
     */
    public static String external(String parentCall, String childCall) {
        if (parentCall == null || parentCall.isBlank() || childCall == null || childCall.isBlank()) {
            throw new IllegalArgumentException("本地委派缺少父子调用标识");
        }
        return PREFIX + encode(parentCall) + "." + encode(childCall);
    }

    /**
     * 从外部请求提取本地委派的中断恢复凭据。
     *
     * @param call 当前工具调用
     * @param answer 当前中断的响应内容
     * @return 从外部请求提取本地委派的中断恢复凭据
     */
    public static Map.Entry<String, Object> incoming(String call, Object answer) {
        if (!call.startsWith(PREFIX)) {
            return Map.entry(call, answer);
        }
        String[] parts = call.substring(PREFIX.length()).split("\\.", -1);
        if (parts.length != 2) {
            throw new IllegalArgumentException("本地委派恢复凭据无效");
        }
        String parent = decode(parts[0]);
        String child = decode(parts[1]);
        if (!external(parent, child).equals(call)) {
            throw new IllegalArgumentException("本地委派恢复凭据无效");
        }
        return Map.entry(parent, Map.of(CHILD_CALL, child, "answer", answer));
    }

    /**
     * 将本地子智能体中断转换为前端可恢复的父子调用标识。
     *
     * @param raw runtime 输出或协议事件
     */
    public static void externalize(Object raw) {
        if (!(raw instanceof OutputSchema output)
                || !(output.getPayload() instanceof InteractionOutput interaction)
                || !(interaction.getValue() instanceof ToolCallInterruptRequest request)) {
            return;
        }
        Map<String, Object> context = request.getExtraFields();
        String parent = request.getToolCallId();
        if (context != null && Boolean.TRUE.equals(context.get(LOCAL_CONTEXT))
                && parent != null && !parent.startsWith(PREFIX)
                && context.get(CHILD_CALL) instanceof String child) {
            request.setToolCallId(external(parent, child));
        }
    }

    private static String encode(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String decode(String value) {
        return new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
    }
}
