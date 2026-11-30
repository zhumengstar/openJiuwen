/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.support;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * 在同步业务边界有界等待异步模型结果，并传播原始失败原因。
 *
 * @since 0.1.0
 */
public final class ModelCalls {
    private ModelCalls() { }

    /**
     * 执行不带工具的独立模型判断，并限制等待预算。
     * 模型 timeout 控制单次调用的空闲等待，future.get 另行限制本次业务等待的总时长。
     * 结束等待时取消未完成的结果 future；是否终止底层请求取决于模型客户端的取消传播能力。
     *
     * @param model 独立模型
     * @param messages 本次判断消息
     * @param maxTokens 输出预算
     * @param timeout 调用超时
     * @return 模型响应
     * @throws Exception 模型失败、超时或调用被中断
     */
    public static AssistantMessage invoke(Model model, List<BaseMessage> messages, int maxTokens, Duration timeout)
            throws Exception {
        var future = model.invoke(messages, ModelInvokeOptions.builder()
                .tools(List.of()).temperature(0.0F).maxTokens(maxTokens)
                .timeout(timeout.toMillis() / 1000.0F).build()).toCompletableFuture();
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException exception) {
            if (exception.getCause() instanceof Exception cause) {
                throw cause;
            }
            if (exception.getCause() instanceof Error error) {
                throw error;
            }
            throw exception;
        } finally {
            if (!future.isDone()) {
                future.cancel(true);
            }
        }
    }
}
