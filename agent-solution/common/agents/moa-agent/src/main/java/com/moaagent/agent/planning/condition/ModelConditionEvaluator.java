/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.planning.condition;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.moaagent.agent.support.BusinessResultExtractor;
import com.moaagent.agent.support.Cancellations;
import com.moaagent.agent.support.Json;
import com.moaagent.agent.support.LogFields;
import com.moaagent.agent.support.ModelCalls;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.session.AgentSessionApi;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 使用不带工具的独立模型调用理解自然语言条件及前序实际结果。
 *
 * @since 0.1.0
 */
public class ModelConditionEvaluator implements ConditionEvaluator, AutoCloseable {
    static final String PROMPT = com.moaagent.agent.support.PromptTemplates.defaultPrompt("condition-evaluation");
    private static final Logger LOGGER = LoggerFactory.getLogger(ModelConditionEvaluator.class);
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private final Model model;
    private final String systemPrompt;
    private final Duration timeout;
    private final int maxTokens;
    private final int maxInputCharacters;
    private final ThreadPoolExecutor executor;

    public ModelConditionEvaluator(Model model, Duration timeout, int maxTokens, int maxInputCharacters) {
        this(model, timeout, maxTokens, maxInputCharacters, PROMPT);
    }

    public ModelConditionEvaluator(Model model, Duration timeout, int maxTokens, int maxInputCharacters,
            String systemPrompt) {
        if (model == null || timeout == null || timeout.toMillis() <= 0 || maxTokens <= 0 || maxInputCharacters <= 0) {
            throw new IllegalArgumentException("条件模型、正数超时、token 和输入预算必须提供");
        }
        this.model = model;
        this.systemPrompt = com.moaagent.agent.support.PromptTemplates.requireText(systemPrompt);
        this.timeout = timeout;
        this.maxTokens = maxTokens;
        this.maxInputCharacters = maxInputCharacters;
        this.executor = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16), task -> {
            Thread thread = new Thread(task, "moa-condition-model");
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((worker, error) -> LOGGER.error(
                    "[MOA-CONDITION-MODEL] worker={} errorType={}", worker.getName(),
                    error.getClass().getSimpleName()));
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    @Override
    public ConditionDecision evaluate(ConditionEvaluationRequest request, AgentSessionApi session) {
        long started = System.nanoTime();
        Future<ConditionDecision> future = null;
        try {
            String input = Json.write(request);
            if (input.length() > maxInputCharacters) {
                return unavailable(session, started, "INPUT_TOO_LARGE");
            }
            future = executor.submit(() -> parse(ModelCalls.invoke(model, List.of(new SystemMessage(systemPrompt),
                    new UserMessage(input)), maxTokens, timeout)));
            ConditionDecision decision = future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            LOGGER.info("[MOA-CONDITION-MODEL] session={} decision={} elapsedMs={}", LogFields.session(session),
                    decision.decision(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            return decision;
        } catch (TimeoutException exception) {
            return unavailable(session, started, "MODEL_TIMEOUT");
        } catch (InterruptedException exception) {
            throw Cancellations.propagate("MOA-CONDITION-MODEL interrupted", exception);
        } catch (Exception exception) {
            return unavailable(session, started, "MODEL_RESPONSE_UNAVAILABLE");
        } finally {
            if (future != null && !future.isDone()) {
                future.cancel(true);
                executor.purge();
            }
        }
    }

    private static ConditionDecision parse(AssistantMessage answer) throws Exception {
        if (answer == null || answer.getToolCalls() != null && !answer.getToolCalls().isEmpty()
                || answer.getFinishReason() != null && !List.of("stop", "null").contains(answer.getFinishReason())) {
            throw new IllegalArgumentException("模型条件判断未正常完成");
        }
        String content = BusinessResultExtractor.extract(answer.getContentAsString());
        if (content == null || content.isBlank() || content.length() > 16000) {
            throw new IllegalArgumentException("模型条件判断为空或超过限制");
        }
        JsonNode node = MAPPER.readValue(content, JsonNode.class);
        if (!node.isObject() || node.size() != 2 || !node.path("decision").isTextual()
                || !node.path("reason").isTextual()) {
            throw new IllegalArgumentException("模型条件判断格式非法");
        }
        return new ConditionDecision(ConditionDecision.Action.valueOf(node.get("decision").textValue()),
                node.get("reason").textValue());
    }

    private static ConditionDecision unavailable(AgentSessionApi session, long started, String code) {
        LOGGER.warn("[MOA-CONDITION-MODEL] session={} decision=NEEDS_CLARIFICATION code={} elapsedMs={}",
                LogFields.session(session), code, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        return ConditionDecision.blocked(code);
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
