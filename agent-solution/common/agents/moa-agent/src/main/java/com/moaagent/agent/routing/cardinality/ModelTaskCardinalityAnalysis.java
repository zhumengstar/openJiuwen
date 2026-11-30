/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing.cardinality;

import com.moaagent.agent.routing.context.RoutingAnalysisInput;
import com.moaagent.agent.support.BusinessResultExtractor;
import com.moaagent.agent.support.Cancellations;
import com.moaagent.agent.support.Json;
import com.moaagent.agent.support.ModelCalls;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 使用模型分析请求的任务数量，并校验模型输出。
 *
 * @since 0.1.0
 */
public final class ModelTaskCardinalityAnalysis implements TaskCardinalityAnalysis {
    private static final Logger LOGGER = LoggerFactory.getLogger(ModelTaskCardinalityAnalysis.class);
    private static final String PROMPT = com.moaagent.agent.support.PromptTemplates.defaultPrompt("task-cardinality");

    private final Model model;
    private final String systemPrompt;
    private final Duration timeout;
    private final int maxTokens;

    public ModelTaskCardinalityAnalysis(Model model, Duration timeout) {
        this(model, timeout, 1024);
    }

    public ModelTaskCardinalityAnalysis(Model model, Duration timeout, int maxTokens) {
        this(model, timeout, maxTokens, PROMPT);
    }

    public ModelTaskCardinalityAnalysis(Model model, Duration timeout, int maxTokens, String systemPrompt) {
        if (model == null || timeout == null || timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("任务数模型与正数超时必须提供");
        }
        this.model = model;
        this.systemPrompt = com.moaagent.agent.support.PromptTemplates.requireText(systemPrompt);
        this.timeout = timeout;
        if (maxTokens <= 0) {
            throw new IllegalArgumentException("任务数输出 token 预算必须为正数");
        }
        this.maxTokens = maxTokens;
    }

    @Override
    public TaskCardinality classify(RoutingAnalysisInput input) {
        if (input == null || input.query() == null || input.query().isBlank()) {
            return TaskCardinality.UNKNOWN;
        }
        long started = System.nanoTime();
        try {
            AssistantMessage answer = ModelCalls.invoke(model, List.of(new SystemMessage(systemPrompt),
                    new UserMessage(Json.write(input.modelData()))), maxTokens, timeout);
            if (answer == null || answer.getToolCalls() != null && !answer.getToolCalls().isEmpty()) {
                throw new IllegalArgumentException("任务数模型必须返回单个分类标签");
            }
            String text = BusinessResultExtractor.extract(answer.getContentAsString());
            if (text == null || text.length() > 32) {
                throw new IllegalArgumentException("任务数标签无效");
            }
            TaskCardinality result = TaskCardinality.valueOf(text.strip());
            LOGGER.info("[MOA-CARDINALITY] source=MODEL outcome={} elapsedMs={}", result,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            return result;
        } catch (InterruptedException exception) {
            LOGGER.warn("[MOA-CARDINALITY] source=MODEL outcome=CANCELLED reason=interrupted");
            throw Cancellations.propagate("MOA-CARDINALITY interrupted", exception);
        } catch (Exception exception) {
            LOGGER.warn("[MOA-CARDINALITY] source=MODEL outcome=UNKNOWN reason=model_error errorType={} elapsedMs={}",
                    exception.getClass().getSimpleName(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            return TaskCardinality.UNKNOWN;
        }
    }
}
