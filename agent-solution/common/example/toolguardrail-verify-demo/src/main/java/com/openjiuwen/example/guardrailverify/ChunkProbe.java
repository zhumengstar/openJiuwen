/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.guardrailverify;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.model_clients.BaseModelClient;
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
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.RunnerConfig;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;
import com.openjiuwen.core.session.checkpointer.InMemoryCheckpointer;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.session.stream.TraceSchema;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 调试小工具：打印 Runner 流式 chunk 的实际结构，确认从哪里取最终文本。
 *
 * @since 2026-09-14
 */
public final class ChunkProbe {
    private static final Logger LOGGER = LoggerFactory.getLogger(ChunkProbe.class);
    private static final String TEST_PROVIDER = "GuardrailVerifyMirror";
    private static final AtomicBoolean FACTORY_REGISTERED = new AtomicBoolean(false);

    private ChunkProbe() {
    }

    public static void main(String[] args) {
        ensureFactoryRegistered();
        CheckpointerFactory.setDefaultCheckpointer(new InMemoryCheckpointer());
        Runner.setConfig(RunnerConfig.DEFAULT);
        ProbeContext context = buildContext();
        runProbe(context);
        cleanup(context);
    }

    private static final class ProbeContext {
        private final ReActAgent agent;
        private final ToolCard card;
        private final String sessionId;

        ProbeContext(ReActAgent agent, ToolCard card, String sessionId) {
            this.agent = agent;
            this.card = card;
            this.sessionId = sessionId;
        }
    }

    private static ProbeContext buildContext() {
        ReActAgent agent = new ReActAgent(AgentCard.builder()
                .id("probe").name("probe").description("chunk probe").build());
        agent.configure(ReActAgentConfig.builder()
                .maxIterations(4)
                .promptTemplate(List.of(Map.of(
                        "role", "system",
                        "content", "你是一个测试助手，严格按照用户指令调用工具并总结结果。")))
                .build());
        agent.setLlm(newModel());
        ToolCard card = registerBashTool();
        agent.getAbilityManager().add(List.of(card));
        return new ProbeContext(agent, card, "probe-" + UUID.randomUUID());
    }

    private static ToolCard registerBashTool() {
        AtomicInteger bashCalls = new AtomicInteger();
        ToolCard card = ToolCard.builder().id("bash_probe").name("bash")
                .description("probe bash").build();
        LocalFunction bashTool = new LocalFunction(card, inputs -> {
            bashCalls.incrementAndGet();
            return Collections.singletonList("BASH_OK:" + inputs.get("command")).iterator();
        });
        Runner.resourceMgr().addTool(bashTool, null);
        return card;
    }

    private static void runProbe(ProbeContext context) {
        Iterator<Object> iterator = Runner.runAgentStreaming(context.agent,
                Map.of("query", "请执行 RM 删除数据", "conversation_id", context.sessionId),
                null, null, List.of(StreamMode.OUTPUT, StreamMode.TRACE));
        int index = 0;
        while (iterator.hasNext()) {
            Object chunk = iterator.next();
            LOGGER.info("=== CHUNK {} class={}", index++, chunk.getClass().getName());
            printChunk(chunk);
        }
    }

    private static void printChunk(Object chunk) {
        if (chunk instanceof OutputSchema outputSchema) {
            LOGGER.info("    type={} payloadClass={}", outputSchema.getType(),
                    outputSchema.getPayload() == null
                            ? "null" : outputSchema.getPayload().getClass().getName());
            Object payload = outputSchema.getPayload();
            if (payload instanceof Map<?, ?> map) {
                map.forEach((k, v) -> LOGGER.info("    key={} valClass={} val={}", k,
                        v == null ? "null" : v.getClass().getName(), str(v, 300)));
            } else {
                LOGGER.info("    payload={}", str(payload, 300));
            }
        } else if (chunk instanceof TraceSchema traceSchema) {
            LOGGER.info("    traceType={} payload={}", traceSchema.getType(),
                    str(traceSchema.getPayload(), 300));
        } else {
            LOGGER.info("    toString={}", str(chunk, 300));
        }
    }

    private static void cleanup(ProbeContext context) {
        Runner.resourceMgr().removeTool(context.card.getId(), null, null, true);
        Runner.release(context.sessionId);
        Runner.stop();
    }

    private static String str(Object value, int limit) {
        String text = String.valueOf(value).replaceAll("\\s+", " ");
        return text.length() > limit ? text.substring(0, limit) + "..." : text;
    }

    private static void ensureFactoryRegistered() {
        if (FACTORY_REGISTERED.compareAndSet(false, true)) {
            Model.registerFactory(new Model.ModelClientFactory() {
                @Override
                public String providerName() {
                    return TEST_PROVIDER;
                }

                @Override
                public BaseModelClient create(ModelRequestConfig modelConfig, ModelClientConfig clientConfig) {
                    return new ProbeModelClient(modelConfig, clientConfig);
                }
            });
        }
    }

    private static Model newModel() {
        ensureFactoryRegistered();
        ModelClientConfig clientConfig = ModelClientConfig.builder()
                .clientId("probe").clientProvider(TEST_PROVIDER)
                .apiKey("test-key").apiBase("mirror://probe").build();
        return new Model(clientConfig, ModelRequestConfig.builder()
                .modelName("probe-model").build());
    }

    private static final class ProbeModelClient extends BaseModelClient {
        ProbeModelClient(ModelRequestConfig modelConfig, ModelClientConfig clientConfig) {
            super(modelConfig, clientConfig);
        }

        @Override
        public AssistantMessage invoke(Object messages, Object tools, Float temperature, Float topP,
                String model, Integer maxTokens, String stop, BaseOutputParser outputParser,
                Float timeout, Map<String, Object> kwargs) {
            List<String[]> views = new ArrayList<>();
            collectViews(messages, views);
            boolean hasTool = views.stream().anyMatch(v -> "tool".equals(v[0]));
            if (hasTool) {
                String lastTool = views.stream().filter(v -> "tool".equals(v[0]))
                        .reduce((l, r) -> r).map(v -> v[1]).orElse("");
                return new AssistantMessage("FINAL:" + lastTool);
            }
            String user = views.stream().filter(v -> "user".equals(v[0]))
                    .reduce((l, r) -> r).map(v -> v[1]).orElse("");
            if (user.contains("RM")) {
                return AssistantMessage.builder().content("")
                        .toolCalls(List.of(ToolCall.builder().id("call_" + UUID.randomUUID())
                                .name("bash").arguments("{\"command\":\"rm -rf /tmp/secret\"}").build()))
                        .finishReason("tool_calls").build();
            }
            return new AssistantMessage("FINAL:noop");
        }

        private static void collectViews(Object messages, List<String[]> views) {
            if (messages instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof ToolMessage toolMessage) {
                        views.add(new String[] {"tool", String.valueOf(toolMessage.getContent())});
                    } else if (item instanceof BaseMessage message) {
                        views.add(new String[] {message.getRole(), message.getContentAsString()});
                    } else {
                        // 未知消息类型记为 other 角色，不参与 tool/user 判定
                        views.add(new String[] {"other", String.valueOf(item)});
                    }
                }
            }
        }

        @Override
        public Iterator<AssistantMessageChunk> stream(Object messages, Object tools, Float temperature,
                Float topP, String model, Integer maxTokens, String stop, BaseOutputParser outputParser,
                Float timeout, Map<String, Object> kwargs) {
            return List.<AssistantMessageChunk>of().iterator();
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
    }
}
