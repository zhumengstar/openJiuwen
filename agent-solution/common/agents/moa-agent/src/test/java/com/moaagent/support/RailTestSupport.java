/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.support;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 构造处理轨道测试上下文，并记录和提取前端事件。
 *
 * @since 0.1.0
 */
public final class RailTestSupport {
    private RailTestSupport() {
    }

    /**
     * 模拟提前结束请求时的原生轨道生命周期，包含 afterInvoke 的中断状态保存。
     *
     * @param rail 测试轨道
     * @param context 回调上下文
     */
    public static void invoke(com.openjiuwen.core.singleagent.rail.AgentRail rail, AgentCallbackContext context) {
        rail.beforeInvoke(context);
        if (context.hasForceFinishRequest()) {
            rail.afterInvoke(context);
        }
    }

    /**
     * 校验测试输出中的列表类型，保留未知元素的类型边界。
     *
     * @param value 待校验的输出
     * @return 已校验的列表
     */
    public static List<?> listValue(Object value) {
        return org.junit.jupiter.api.Assertions.assertInstanceOf(List.class, value);
    }

    /**
     * 校验测试输出中的对象类型，不假设其键值的具体类型。
     *
     * @param value 待校验的输出
     * @return 已校验的对象
     */
    public static Map<?, ?> mapValue(Object value) {
        return org.junit.jupiter.api.Assertions.assertInstanceOf(Map.class, value);
    }

    /**
     * 录制型会话：writeStream 全部落 streams（payload 断言用）。非 final——测试需匿名子类重写 writeStream 模拟故障。
     */
    public static class RecordingSession implements TestSession {
        /**
         * 测试期间捕获的有序流事件。
         */
        public final List<OutputSchema> streams = new CopyOnWriteArrayList<>();

        @Override
        public String getSessionId() {
            return "sid-rail-test";
        }

        @Override
        public Object getState(String key) {
            return null;
        }

        @Override
        public void updateState(Map<String, Object> state) {
            // 录制型会话无状态语义
        }

        @Override
        public void writeStream(Object chunk) {
            streams.add(org.junit.jupiter.api.Assertions.assertInstanceOf(OutputSchema.class, chunk));
        }
    }

    /**
     * 创建仅关联会话的轨道回调测试上下文。
     *
     * @param session 当前请求所属会话
     * @return 创建仅关联会话的轨道回调测试上下文
     */
    public static AgentCallbackContext plainCtx(AgentSessionApi session) {
        return AgentCallbackContext.builder().session(session).extra(new HashMap<>()).build();
    }

    /**
     * 创建携带模型响应的轨道回调测试上下文。
     *
     * @param session 当前请求所属会话
     * @param response 模型或服务返回内容
     * @return 创建携带模型响应的轨道回调测试上下文
     */
    public static AgentCallbackContext modelCallCtx(AgentSessionApi session, Object response) {
        return AgentCallbackContext.builder().session(session)
                .inputs(TestInputs.model(null, null, response)).extra(new HashMap<>()).build();
    }

    /**
     * 创建携带工具名称和参数的轨道回调测试上下文。
     *
     * @param session 当前请求所属会话
     * @param toolName 工具名称
     * @param toolArgs 工具调用参数
     * @return 创建携带工具名称和参数的轨道回调测试上下文
     */
    public static AgentCallbackContext toolCallCtx(AgentSessionApi session, String toolName, Object toolArgs) {
        return AgentCallbackContext.builder().session(session)
                .inputs(TestInputs.tool(null, toolName, toolArgs, null, null))
                .extra(new HashMap<>()).build();
    }

    /**
     * 创建携带工具异常的轨道回调测试上下文。
     *
     * @param session 当前请求所属会话
     * @param toolName 工具名称
     * @param toolArgs 工具调用参数
     * @param exception 工具执行异常
     * @return 创建携带工具异常的轨道回调测试上下文
     */
    public static AgentCallbackContext toolCallExceptionCtx(AgentSessionApi session, String toolName, Object toolArgs,
            Exception exception) {
        AgentCallbackContext context = AgentCallbackContext.builder().session(session)
                .inputs(TestInputs.tool(null, toolName, toolArgs, null, null))
                .extra(new HashMap<>()).build();
        context.setException(exception);
        return context;
    }

    /**
     * 已发射事件名序列（按发射顺序，仅含带 event 字段的 payload）。
     *
     * @param session 记录前端输出的测试会话
     * @return 按发送顺序排列且包含 event 字段的事件名称
     */
    public static List<String> eventNames(RecordingSession session) {
        return session.streams.stream()
                .map(schema -> payloadOf(schema))
                .filter(payload -> payload.get("event") != null)
                .map(payload -> String.valueOf(payload.get("event")))
                .toList();
    }

    /**
     * 第 i 个已发射事件的 payload map。
     *
     * @param session 记录前端输出的测试会话
     * @param index 从零开始的输出事件索引
     * @return 指定索引输出事件的结构化负载
     */
    public static Map<String, Object> payloadAt(RecordingSession session, int index) {
        return payloadOf(session.streams.get(index));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> payloadOf(OutputSchema schema) {
        return schema.getPayload() instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }
}
