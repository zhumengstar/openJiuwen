/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.it.staged;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.modelclients.BaseModelClient;
import com.openjiuwen.core.foundation.llm.output_parsers.BaseOutputParser;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.AudioGenerationResponse;
import com.openjiuwen.core.foundation.llm.schema.ImageGenerationResponse;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.foundation.llm.schema.VideoGenerationResponse;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 脚本化模型（零 LLM IT 的驱动源）：provider=moa-l1-scripted，按调用顺序出票。
 * 每次 LLM 调用弹出一条预置 AssistantMessage（工具调用或终答文本），
 * 中断/恢复跨轮共享同一队列（Model/handler 为单例，队列静态）。
 *
 * @since 0.1.0
 */
final class ScriptedModelFactory implements Model.ModelClientFactory {
    static final String PROVIDER = "moa-l1-scripted";

    private static final Queue<AssistantMessage> SCRIPT = new ConcurrentLinkedQueue<>();
    private static final AtomicBoolean REGISTERED = new AtomicBoolean();
    private static final java.util.concurrent.atomic.AtomicInteger CALLS = new java.util.concurrent.atomic
            .AtomicInteger();
    private static volatile Runnable beforeResponse = () -> { };
    private static final Queue<String> PROMPTS = new ConcurrentLinkedQueue<>();

    private ScriptedModelFactory() {
    }

    /**
     * 幂等注册；必须在 Spring 上下文构建 handler（构造 Model）之前调用。
     */
    static void ensureRegistered() {
        if (REGISTERED.compareAndSet(false, true)) {
            Model.registerFactory(new ScriptedModelFactory());
        }
    }

    static void reset(AssistantMessage... turns) {
        beforeResponse = () -> { };
        CALLS.set(0);
        PROMPTS.clear();
        SCRIPT.clear();
        SCRIPT.addAll(List.of(turns));
    }

    static void beforeResponse(Runnable action) {
        beforeResponse = action;
    }

    static int calls() {
        return CALLS.get();
    }

    static List<String> prompts() {
        return List.copyOf(PROMPTS);
    }

    static boolean exhausted() {
        return SCRIPT.isEmpty();
    }

    /**
     * 预置一条工具调用轮。
     *
     * @param id 模拟工具调用的唯一标识
     * @param name 工具或前端事件名称
     * @param argumentsJson 模拟工具调用的 JSON 参数
     * @return 仅包含指定工具调用的模型响应
     */
    static AssistantMessage toolCall(String id, String name, String argumentsJson) {
        AssistantMessage message = new AssistantMessage();
        message.setToolCalls(List.of(new ToolCall(
                id, "function", name, argumentsJson, null)));
        return message;
    }

    /**
     * 预置一条纯文本轮（终答）。
     *
     * @param content 模拟模型输出的正文
     * @return 包含指定正文的模拟模型响应
     */
    static AssistantMessage text(String content) {
        return new AssistantMessage(content);
    }

    /**
     * 预置一条带 reasoning 的工具调用轮（驱动 ThinkingEventRail 的 think 对）。
     *
     * @param reasoning 模拟模型输出的推理内容
     * @param id 模拟工具调用的唯一标识
     * @param name 工具或前端事件名称
     * @param argumentsJson 模拟工具调用的 JSON 参数
     * @return 同时包含推理内容和工具调用的模型响应
     */
    static AssistantMessage reasoningToolCall(String reasoning, String id, String name, String argumentsJson) {
        AssistantMessage message = toolCall(id, name, argumentsJson);
        message.setReasoningContent(reasoning);
        return message;
    }

    /**
     * 预置一条带 reasoning 的终答轮（finishReason=stop 驱动 final_answer_chunk）。
     *
     * @param reasoning 模拟模型输出的推理内容
     * @param content 模拟模型输出的正文
     * @return 包含推理内容且以 stop 结束的模型响应
     */
    static AssistantMessage reasoningFinalAnswer(String reasoning, String content) {
        AssistantMessage message = new AssistantMessage(content);
        message.setReasoningContent(reasoning);
        message.setFinishReason("stop");
        return message;
    }

    @Override
    public String providerName() {
        return PROVIDER;
    }

    @Override
    public BaseModelClient create(ModelRequestConfig modelConfig, ModelClientConfig clientConfig) {
        return new ScriptedModelClient(modelConfig, clientConfig);
    }

    private static final class ScriptedModelClient extends BaseModelClient {
        ScriptedModelClient(ModelRequestConfig modelConfig, ModelClientConfig clientConfig) {
            super(modelConfig, clientConfig);
        }

        @Override
        public AssistantMessage invoke(Object messages, Object tools, Float temperature, Float topP,
                String model, Integer maxTokens, String stop, BaseOutputParser outputParser,
                Float timeout, Map<String, Object> kwargs) {
            PROMPTS.add(com.moaagent.agent.support.Json.write(messages));
            return nextTurn();
        }

        @Override
        public Iterator<AssistantMessageChunk> stream(Object messages, Object tools, Float temperature,
                Float topP, String model, Integer maxTokens, String stop, BaseOutputParser outputParser,
                Float timeout, Map<String, Object> kwargs) {
            PROMPTS.add(com.moaagent.agent.support.Json.write(messages));
            AssistantMessage turn = nextTurn();
            AssistantMessageChunk chunk = new AssistantMessageChunk();
            chunk.setContent(turn.getContent());
            chunk.setToolCalls(turn.getToolCalls());
            chunk.setReasoningContent(turn.getReasoningContent());
            chunk.setFinishReason(turn.getFinishReason());
            return List.of(chunk).iterator();
        }

        @Override
        public ImageGenerationResponse generateImage(List<UserMessage> messages, String model, String size,
                String negativePrompt, int count, boolean promptExtend, boolean watermark, int seed,
                Map<String, Object> kwargs) {
            throw new UnsupportedOperationException();
        }

        @Override
        public AudioGenerationResponse generateSpeech(List<UserMessage> messages, String model, String voice,
                String languageType, Map<String, Object> kwargs) {
            throw new UnsupportedOperationException();
        }

        @Override
        public VideoGenerationResponse generateVideo(List<UserMessage> messages, String imgUrl, String audioUrl,
                String model, String size, String resolution, int duration, boolean promptExtend,
                boolean watermark, String negativePrompt, Integer seed, Map<String, Object> kwargs) {
            throw new UnsupportedOperationException();
        }

        private static AssistantMessage nextTurn() {
            CALLS.incrementAndGet();
            beforeResponse.run();
            AssistantMessage next = SCRIPT.poll();
            if (next == null) {
                throw new IllegalStateException("scripted model turns exhausted");
            }
            return next;
        }
    }
}
