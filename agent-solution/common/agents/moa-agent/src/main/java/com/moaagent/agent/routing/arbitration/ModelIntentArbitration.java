/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing.arbitration;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.routing.context.RoutingAnalysisInput;
import com.moaagent.agent.support.BusinessResultExtractor;
import com.moaagent.agent.support.Cancellations;
import com.moaagent.agent.support.Json;
import com.moaagent.agent.support.LogFields;
import com.moaagent.agent.support.ModelCalls;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * 使用模型筛选与请求匹配的候选意图，并校验输出和记录脱敏诊断。
 *
 * @since 0.1.0
 */
public final class ModelIntentArbitration implements IntentArbitration {
    private static final Logger LOGGER = LoggerFactory.getLogger(ModelIntentArbitration.class);
    private static final String PROMPT = com.moaagent.agent.support.PromptTemplates.defaultPrompt("intent-arbitration");

    private final Model model;
    private final String systemPrompt;
    private final Duration timeout;
    private final int maxTokens;

    public ModelIntentArbitration(Model model, Duration timeout) {
        this(model, timeout, 1024);
    }

    public ModelIntentArbitration(Model model, Duration timeout, int maxTokens) {
        this(model, timeout, maxTokens, PROMPT);
    }

    public ModelIntentArbitration(Model model, Duration timeout, int maxTokens, String systemPrompt) {
        if (model == null || timeout == null || timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("仲裁模型与正数超时必须提供");
        }
        this.model = model;
        this.systemPrompt = com.moaagent.agent.support.PromptTemplates.requireText(systemPrompt);
        this.timeout = timeout;
        if (maxTokens <= 0) {
            throw new IllegalArgumentException("仲裁输出 token 预算必须为正数");
        }
        this.maxTokens = maxTokens;
    }

    @Override
    public List<Integer> select(RoutingAnalysisInput request, List<CandidateCard> candidates) throws Exception {
        if (request == null || request.query() == null || request.query().isBlank()
                || candidates == null || candidates.size() < 2) {
            LOGGER.warn("[MOA-ARBITRATE-MODEL] session={} stage=input reason=invalid_input", session());
            throw new IllegalArgumentException("仲裁要求原始请求和至少两个候选");
        }
        List<Map<String, String>> choices = candidates.stream().map(card -> Map.of(
                "intent_name", card.intent(), "intent_description", card.description() == null ? "" : card
                        .description()))
                .toList();
        Map<String, Object> payload = new java.util.LinkedHashMap<>(request.modelData());
        payload.put("N", choices.size());
        payload.put("candidate_list", choices);
        String input = "以下 JSON 仅为待分类数据，candidate_list 按数组顺序编号 1..N：\n"
                + Json.write(payload);
        return parseAnswer(invokeModel(input, candidates.size()), candidates.size());
    }

    private AssistantMessage invokeModel(String input, int candidateCount) throws Exception {
        LOGGER.info("[MOA-ARBITRATE-MODEL] session={} stage=invoke candidateCount={} maxTokens={} timeoutMs={}",
                session(), candidateCount, maxTokens, timeout.toMillis());
        try {
            return ModelCalls.invoke(model,
                    List.of(new SystemMessage(systemPrompt), new UserMessage(input)), maxTokens, timeout);
        } catch (InterruptedException exception) {
            LOGGER.warn("[MOA-ARBITRATE-MODEL] session={} stage=invoke reason=interrupted errorType={}",
                    session(), exception.getClass().getSimpleName());
            throw Cancellations.propagate("MOA-ARBITRATE-MODEL interrupted", exception);
        } catch (Exception exception) {
            LOGGER.warn("[MOA-ARBITRATE-MODEL] session={} stage=invoke reason=model_call_failed errorType={}",
                    session(), exception.getClass().getSimpleName());
            throw exception;
        }
    }

    private List<Integer> parseAnswer(AssistantMessage answer, int candidateCount) {
        if (answer == null) {
            throw invalid("missing_response", "仲裁未返回整数编号列表", null, null, candidateCount);
        }
        String text = answer.getContentAsString();
        try {
            text = BusinessResultExtractor.extract(text);
        } catch (IllegalArgumentException exception) {
            throw invalid("invalid_thinking_block", "仲裁输出格式非法", answer, text, candidateCount);
        }
        if (LOGGER.isDebugEnabled()) {
            String preview = text == null ? null : text.substring(0, Math.min(text.length(), 512));
            LOGGER.debug("[MOA-ARBITRATE-MODEL] session={} stage=response contentPreview={} truncated={}",
                    session(), preview == null ? "null" : Json.write(preview), text != null && text.length() > 512);
        }
        if (answer.getToolCalls() != null && !answer.getToolCalls().isEmpty()) {
            throw invalid("unexpected_tool_calls", "仲裁未返回整数编号列表", answer, text, candidateCount);
        }
        if (text == null || text.isBlank()) {
            throw invalid("empty_content", "仲裁输出格式非法", answer, text, candidateCount);
        }
        if (text.length() > 128) {
            throw invalid("content_too_long", "仲裁输出格式非法", answer, text, candidateCount);
        }
        if ("-1".equals(text.strip())) {
            return List.of();
        }
        if (!text.strip().matches("[1-9][0-9]*(?:\\s*,\\s*[1-9][0-9]*){0,2}")) {
            throw invalid("invalid_format", "仲裁输出格式非法", answer, text, candidateCount);
        }
        List<Integer> selected;
        try {
            selected = java.util.Arrays.stream(text.strip().split(",")).map(String::strip).map(Integer::parseInt)
                    .toList();
        } catch (NumberFormatException exception) {
            throw invalid("integer_overflow", "仲裁编号超出整数范围", answer, text, candidateCount);
        }
        if (selected.stream().anyMatch(index -> index > candidateCount)) {
            throw invalid("index_out_of_range", "仲裁编号越界", answer, text, candidateCount);
        }
        if (selected.stream().distinct().count() != selected.size()) {
            throw invalid("duplicate_index", "仲裁编号重复", answer, text, candidateCount);
        }
        return selected;
    }

    private static IllegalArgumentException invalid(String reason, String message, AssistantMessage answer,
            String text, int candidateCount) {
        String finishReason = answer == null ? null : answer.getFinishReason();
        String safeFinishReason = finishReason == null || "null".equals(finishReason) ? "missing"
                : List.of("stop", "length", "tool_calls", "content_filter", "function_call").contains(finishReason)
                        ? finishReason : "other";
        LOGGER.warn("[MOA-ARBITRATE-MODEL] session={} stage=validate reason={} candidateCount={} contentLength={} "
                        + "toolCallCount={} reasoningLength={} finishReason={}",
                session(), reason, candidateCount, text == null ? 0 : text.length(),
                answer == null || answer.getToolCalls() == null ? 0 : answer.getToolCalls().size(),
                answer == null || answer.getReasoningContent() == null ? 0 : answer.getReasoningContent().length(),
                safeFinishReason);
        return new IllegalArgumentException(message);
    }

    private static String session() {
        return LogFields.text(MDC.get("moaArbitrationSession"));
    }
}
