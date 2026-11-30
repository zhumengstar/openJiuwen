/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.authflow.common;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.modelclients.BaseModelClient;
import com.openjiuwen.core.foundation.llm.output_parsers.BaseOutputParser;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.AudioGenerationResponse;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ImageGenerationResponse;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.foundation.llm.schema.VideoGenerationResponse;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Scripted model client: the demo's LLM is a keyword router, so every scenario runs
 * deterministically without credentials or network access.
 *
 * <p>ENTRY (agent-a): a user message containing {@code DELEGATE} calls the injected remote
 * tool {@code agent-b} with the raw user text as {@code remoteInput}; any tool result is
 * echoed as the final answer. WORKER (agent-b): {@code DELETE} calls {@code delete_order},
 * {@code QUERY} calls {@code query_order}; any tool result is echoed.</p>
 *
 * <p>Driving pattern follows the GuardrailVerifyDemo model client; the remote A2A
 * delegation itself is fully real HTTP between the two runtimes.</p>
 *
 * @since 2026-10-21
 */
public class MockAuthflowModelClient extends BaseModelClient {
    /** Name of the remote A2A tool injected by the runtime on agent-a. */
    public static final String REMOTE_TOOL = "agent-b";

    /** Argument the remote tool receives the raw user text under. */
    public static final String REMOTE_INPUT_ARG = "remoteInput";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern ORDER_ID = Pattern.compile("ORDER-?\\d+");

    private final Behavior behavior;

    /**
     * Creates the scripted client.
     *
     * @param modelConfig request-side model config
     * @param clientConfig client-side model config
     * @param behavior script selection
     */
    public MockAuthflowModelClient(ModelRequestConfig modelConfig, ModelClientConfig clientConfig,
            Behavior behavior) {
        super(modelConfig, clientConfig);
        this.behavior = behavior;
    }

    @Override
    public AssistantMessage invoke(Object messages, Object tools, Float temperature, Float topP,
            String model, Integer maxTokens, String stop, BaseOutputParser outputParser,
            Float timeout, Map<String, Object> kwargs) {
        List<MessageView> views = toMessageViews(messages);
        String lastTool = lastOfRole(views, "tool");
        if (lastTool != null) {
            return new AssistantMessage("FINAL: " + lastTool);
        }
        String user = lastOfRole(views, "user");
        if (user == null) {
            return new AssistantMessage("FINAL: noop");
        }
        return switch (behavior) {
            case ENTRY -> entryAnswer(user);
            case WORKER -> workerAnswer(user);
        };
    }

    private AssistantMessage entryAnswer(String user) {
        if (user.contains("DELEGATE")) {
            return toolCall(REMOTE_TOOL, Map.of(REMOTE_INPUT_ARG, user));
        }
        return new AssistantMessage("FINAL: no delegation requested");
    }

    private AssistantMessage workerAnswer(String user) {
        if (user.contains("DELETE")) {
            return toolCall("delete_order", Map.of("order_id", orderIdOf(user)));
        }
        if (user.contains("QUERY")) {
            return toolCall("query_order", Map.of("order_id", orderIdOf(user)));
        }
        return new AssistantMessage("FINAL: no order action requested");
    }

    @Override
    public Iterator<AssistantMessageChunk> stream(Object messages, Object tools, Float temperature,
            Float topP, String model, Integer maxTokens, String stop, BaseOutputParser outputParser,
            Float timeout, Map<String, Object> kwargs) {
        AssistantMessage message = invoke(messages, tools, temperature, topP, model, maxTokens, stop,
                outputParser, timeout, kwargs);
        AssistantMessageChunk chunk = AssistantMessageChunk.builder()
                .role(message.getRole())
                .content(message.getContent())
                .toolCalls(message.getToolCalls())
                .finishReason(message.getFinishReason())
                .build();
        return List.of(chunk).iterator();
    }

    private static AssistantMessage toolCall(String name, Map<String, Object> arguments) {
        return AssistantMessage.builder().content("")
                .toolCalls(List.of(ToolCall.builder().id("call_" + UUID.randomUUID())
                        .name(name).arguments(toJson(arguments)).build()))
                .finishReason("tool_calls").build();
    }

    private static String toJson(Map<String, Object> arguments) {
        try {
            return MAPPER.writeValueAsString(arguments);
        } catch (JsonProcessingException failure) {
            throw new IllegalStateException("Mock argument serialization failed", failure);
        }
    }

    private static String orderIdOf(String user) {
        Matcher matcher = ORDER_ID.matcher(user);
        return matcher.find() ? matcher.group() : "ORDER-123";
    }

    private static String lastOfRole(List<MessageView> views, String role) {
        String last = null;
        for (MessageView view : views) {
            if (role.equals(view.role())) {
                last = view.content();
            }
        }
        return last;
    }

    private static List<MessageView> toMessageViews(Object messages) {
        List<MessageView> result = new ArrayList<>();
        if (messages instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof ToolMessage toolMessage) {
                    result.add(new MessageView("tool", String.valueOf(toolMessage.getContent())));
                } else if (item instanceof BaseMessage message) {
                    result.add(new MessageView(message.getRole(), message.getContentAsString()));
                } else {
                    result.add(new MessageView("other", String.valueOf(item)));
                }
            }
        }
        return result;
    }

    @Override
    public ImageGenerationResponse generateImage(List<UserMessage> messages, String model, String size,
            String negativePrompt, int n, boolean promptExtend, boolean watermark, int seed,
            Map<String, Object> kwargs) {
        throw new UnsupportedOperationException("not used");
    }

    @Override
    public AudioGenerationResponse generateSpeech(List<UserMessage> messages, String model, String voice,
            String languageType, Map<String, Object> kwargs) {
        throw new UnsupportedOperationException("not used");
    }

    @Override
    public VideoGenerationResponse generateVideo(List<UserMessage> messages, String imgUrl,
            String audioUrl, String model, String size, String resolution, int duration,
            boolean promptExtend, boolean watermark, String negativePrompt, Integer seed,
            Map<String, Object> kwargs) {
        throw new UnsupportedOperationException("not used");
    }

    private record MessageView(String role, String content) {
    }

    /** Which script this client follows. */
    public enum Behavior {
        /** agent-a: delegate to the remote agent-b tool. */
        ENTRY,

        /** agent-b: call the local business tools. */
        WORKER
    }
}
