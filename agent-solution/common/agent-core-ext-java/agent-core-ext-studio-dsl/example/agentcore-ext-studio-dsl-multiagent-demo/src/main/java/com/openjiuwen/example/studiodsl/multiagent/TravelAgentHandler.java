/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.multiagent;

import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

/**
 * {@link JiuwenCoreAgentHandler} 子类：为 duck-typed 组 adapter 恢复 0.1.16 的流式反射执行。
 *
 * <p>core 0.1.17 的 {@code Runner.runAgentStreaming} 只分发 RemoteAgent / BaseAgent（新）/
 * legacy BaseAgent / DeepAgent 四类，0.1.16 {@code RunnerImpl.streamAgent} 的 duck-typed 反射
 * （兼容序 {@code stream(inputs, session, modes)} → {@code stream(inputs, session)} →
 * {@code stream(inputs)}）被移除——同步路径仍保留反射（{@code isDuckTypedAgent}），仅流式缺失。
 * demo 的组入口 {@code ResumingGroupHandlerAdapter} 是不继承 core 基类的 POJO
 * （{@code invoke/stream(Object, AgentSessionApi)}），故在本层恢复该反射语义；
 * {@code session} 即 {@code runnerSession} 产出的 {@code AgentSessionApi} 实例，
 * 传入 POJO 的 {@code stream(Object, AgentSessionApi)} 形参（ widening assignment）。</p>
 *
 * @since 0.1.2
 */
public final class TravelAgentHandler extends JiuwenCoreAgentHandler {
    private final Object duckTypedAgent;

    /**
     * Create the handler over a duck-typed group adapter.
     *
     * @param agent the resuming group adapter (plain object with invoke/stream methods)
     * @since 0.1.2
     */
    public TravelAgentHandler(Object agent) {
        super(agent);
        this.duckTypedAgent = agent;
    }

    @Override
    protected Iterator<Object> executeAgentStreaming(Map<String, Object> inputs, Object session,
            List<StreamMode> streamModes) {
        prepareAgentForExecution(duckTypedAgent);
        // 0.1.16 RunnerImpl.streamAgent 的候选参数序（兼容查找，非精确签名匹配）：
        // 重载消歧靠参数兼容性（session 实参 AgentSession 只命中 AgentSessionApi 形参）
        List<List<Object>> candidates = Arrays.asList(
                Arrays.asList(inputs, session, streamModes),
                Arrays.asList(inputs, session),
                Arrays.asList(inputs));
        for (List<Object> args : candidates) {
            Optional<Method> method = findCompatibleMethod("stream", args);
            if (method.isPresent()) {
                return invokeStream(method.get(), args);
            }
        }
        throw new IllegalStateException("agent does not support stream method: " + duckTypedAgent.getClass().getName());
    }

    /**
     * 同步路径同样收回到本层反射：core 0.1.17 的 {@code findArityMethod} 只按方法名 + 参数
     * 个数选方法（无类型兼容检查），{@code invoke(Object, AgentSessionApi)} 与
     * {@code invoke(Object, AgentGroupSession)} 两个 arity-2 重载按 {@code getMethods()}
     * 顺序随机命中——session 实参 {@code AgentSession} 撞上 {@code AgentGroupSession}
     * 形参即 {@code argument type mismatch}（0.1.16 兼容查找无此问题）。
     *
     * @param inputs 执行输入（透传给 duck-typed agent 的 invoke 形参）
     * @param session runner 产出的会话对象（透传给 duck-typed agent 的 invoke 形参）
     * @return duck-typed agent 的同步执行结果（{@code CompletionStage} 已解包）
     */
    @Override
    protected Object executeAgent(Map<String, Object> inputs, Object session) {
        prepareAgentForExecution(duckTypedAgent);
        List<List<Object>> candidates = Arrays.asList(
                Arrays.asList(inputs, session),
                Arrays.asList(inputs));
        for (List<Object> args : candidates) {
            Optional<Method> method = findCompatibleMethod("invoke", args);
            if (method.isPresent()) {
                return awaitIfStage(invokeReflectively(method.get(), args));
            }
        }
        throw new IllegalStateException("agent does not support invoke method: " + duckTypedAgent.getClass().getName());
    }

    private Optional<Method> findCompatibleMethod(String name, List<Object> args) {
        for (Method method : duckTypedAgent.getClass().getMethods()) {
            if (!method.getName().equals(name) || method.getParameterCount() != args.size()) {
                continue;
            }
            if (isCompatible(Arrays.asList(method.getParameterTypes()), args)) {
                return Optional.of(method);
            }
        }
        return Optional.empty();
    }

    private static boolean isCompatible(List<Class<?>> parameterTypes, List<Object> args) {
        for (int i = 0; i < parameterTypes.size(); i++) {
            Object arg = args.get(i);
            // null 实参（如无 modes）不做类型判定，交给 invoke
            if (arg != null && !parameterTypes.get(i).isAssignableFrom(arg.getClass())) {
                return false;
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private Iterator<Object> invokeStream(Method method, List<Object> args) {
        Object result = invokeReflectively(method, args);
        return (Iterator<Object>) result;
    }

    private Object invokeReflectively(Method method, List<Object> args) {
        try {
            return method.invoke(duckTypedAgent, args.toArray());
        } catch (IllegalAccessException | InvocationTargetException e) {
            Throwable cause = e instanceof InvocationTargetException invocation ? invocation.getCause() : e;
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new IllegalStateException("failed to invoke duck-typed agent", cause);
        }
    }

    private static Object awaitIfStage(Object result) {
        if (result instanceof CompletionStage<?> stage) {
            return stage.toCompletableFuture().join();
        }
        return result;
    }
}
