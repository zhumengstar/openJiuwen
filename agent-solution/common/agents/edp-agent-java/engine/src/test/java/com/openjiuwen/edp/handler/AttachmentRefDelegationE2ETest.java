/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.handler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.edp.EdpEngineConfiguration;
import com.openjiuwen.edp.channel.ToolDataChannel;
import com.openjiuwen.edp.config.EdpaFakeRedisClient;
import com.openjiuwen.edp.rail.VersatileDelegateRail;
import com.openjiuwen.edp.tools.CallVersatileTool;
import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.AgentProvider;
import org.a2aproject.sdk.spec.Task;
import org.a2aproject.sdk.spec.TaskState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Primary;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 端到端附件链路集成测试：验证附件引用从请求到出站委托的完整透传。
 *
 * <p>自包含双 runtime 验证完整链路：入站 A2A SendMessage（携带 raw/url 附件）→
 * EdpaExtHandler（覆盖 executeAgent* 前把附件 manifest 追加进 query，
 * 原始 parts 由 runtime 放入 run_context 透传）→
 * ReActAgent + 脚本化 stub 模型（发 call_versatile 工具调用，attachments 携带 attachmentRef）→
 * VersatileDelegateRail（从 run_context 解析 attachmentRef 还原 base64）→
 * a2a_delegate 中断 → A2AEnabledServeOrchestrator → 出站 HTTP → 被调方 handler 收到归一化 parts。</p>
 *
 * <p>关键断言：raw 附件的 base64 内容<b>从不进入 LLM 上下文</b>（模型只看到 attachmentRef
 * 引用），但被调方收到的 raw part 携带完整 bytesBase64。</p>
 *
 * <p>出站 A2A 连接在受限环境（如门禁流水线沙箱）不可用，属外部依赖型 E2E：
 * 与 ExternalStressConcurrencyIntegrationTest 同模式，默认跳过，
 * 以 {@code -Dexternal.e2e.attachref.enabled=true} 显式开启。</p>
 */
@EnabledIfSystemProperty(named = "external.e2e.attachref.enabled", matches = "true")
@SpringBootTest(classes = AttachmentRefDelegationE2ETest.CallerRuntimeApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.application.name=caller-attachref-e2e",
                // engine application.yml 中无默认值的占位符，测试环境下补齐哑值
                "EDP_AGENT_VERSATILE_A2A_URL=http://localhost:8191",
                "EDP_AGENT_MODEL_API_KEY=test-key",
                "EDP_AGENT_MODEL_BASE_URL=http://localhost:0",
                "EDP_MCP_MASTER_URL=http://localhost:19999",
                "EDP_MCP_STANDBY_URL=http://localhost:19999",
                "EDP_MCP_ACCESS_TOKEN=test-token",
                "EDPA_SANDBOX_SERVICE_URL=http://localhost:19998"})
class AttachmentRefDelegationE2ETest {
    private static final String RAW_TEXT = "raw-attachment-payload-1.0.0";

    private static final String RAW_BASE64 = Base64.getEncoder()
            .encodeToString(RAW_TEXT.getBytes(StandardCharsets.UTF_8));

    private static final String URL_VALUE = "https://example.com/attachments/id-card.png";

    private static final String PROVIDER = "AttachRefE2EStubProvider-" + System.nanoTime();

    /** stub 模型看到的最后一条 user 消息内容（含附件 manifest），供断言 LLM 上下文形状。 */
    private static final AtomicReference<String> SEEN_USER_CONTENT = new AtomicReference<>();

    private static final ConcurrentLinkedQueue<ServeRequest> CALLEE_RECEIVED = new ConcurrentLinkedQueue<>();

    private final ObjectMapper mapper = new ObjectMapper();

    @LocalServerPort
    private int callerPort;

    @Autowired
    private A2ARemoteAgentCardRegistry registry;

    @Autowired
    private org.a2aproject.sdk.server.tasks.TaskStore taskStore;

    @Autowired
    private AgentHandler agentHandler;

    private ConfigurableApplicationContext callee;

    @BeforeEach
    void startCallee() {
        CALLEE_RECEIVED.clear();
        SEEN_USER_CONTENT.set(null);
        callee = new SpringApplicationBuilder(CalleeRuntimeApplication.class)
                .properties("server.port=0", "spring.application.name=callee-attachref-e2e",
                        "EDP_AGENT_VERSATILE_A2A_URL=http://localhost:8191", "EDP_AGENT_MODEL_API_KEY=test-key",
                        "EDP_AGENT_MODEL_BASE_URL=http://localhost:0", "EDP_MCP_MASTER_URL=http://localhost:19999",
                        "EDP_MCP_STANDBY_URL=http://localhost:19999", "EDP_MCP_ACCESS_TOKEN=test-token",
                        "EDPA_SANDBOX_SERVICE_URL=http://localhost:19998").run();
        registry.register(VersatileDelegateRail.REMOTE_AGENT_NAME, a2aCard(calleePort()), 5, false);
    }

    @Test
    void attachmentRefFlowsFromRequestThroughDelegationToOutboundA2a() throws Exception {
        // ── 1. 入站：A2A SendMessage 携带 text + raw + url 附件 ──
        String first = postA2a(rpc("SendMessage", "attachref-e2e-1",
                Map.of("message", Map.of("role", "ROLE_USER", "messageId", "msg-attachref-1", "contextId",
                        "ctx-attachref-1", "parts", List.of(
                                Map.of("text", "请分析我上传的附件并给出结论"),
                                Map.of("raw", RAW_BASE64, "filename", "note.txt", "mediaType", "text/plain"),
                                Map.of("url", URL_VALUE, "filename", "id-card.png", "mediaType", "image/png"))))));

        Task completed = awaitCompletedTask(taskId(first));
        assertThat(completed.status().state()).isEqualTo(TaskState.TASK_STATE_COMPLETED);

        assertLlmContextShape();
        assertCalleeDeliveredParts();
    }

    /**
     * 断言 LLM 上下文形状：附件 manifest 进入 user query，raw base64 从不进入。
     */
    private void assertLlmContextShape() {
        String userContent = SEEN_USER_CONTENT.get();
        assertThat(userContent).as("stub model should have observed the user query").isNotNull();
        assertThat(userContent).contains("请分析我上传的附件并给出结论");
        assertThat(userContent).contains("[ATTACHMENTS]");
        assertThat(userContent).as("manifest must expose the raw attachment as an attachmentRef entry")
                .contains("attachmentRef");
        assertThat(userContent).contains("note.txt").contains("id-card.png");
        assertThat(userContent).as("raw base64 must NEVER enter the LLM context").doesNotContain(RAW_BASE64);
    }

    /**
     * 断言被调方收到的出站 parts：委托文本为首 part，归一化 raw/url 附件按序跟随且内容完整。
     */
    private void assertCalleeDeliveredParts() {
        assertThat(CALLEE_RECEIVED).hasSize(1);
        ServeRequest remoteRequest = CALLEE_RECEIVED.peek();
        assertThat(remoteRequest.getMessages()).isNotEmpty();
        Map<String, Object> userMessage = remoteRequest.getMessages().get(0);
        assertThat(String.valueOf(userMessage.get("content"))).contains("query");

        assertThat(userMessage.get("parts")).isNotNull();
        List<Map<String, Object>> deliveredParts = assertInstanceOf(List.class, userMessage.get("parts"));
        assertThat(deliveredParts).extracting(part -> part.get("kind")).containsExactly("text", "raw", "url");
        assertThat(deliveredParts.get(0).get("text")).asString().contains("query_description");

        Map<String, Object> rawPart = deliveredParts.get(1);
        assertThat(rawPart.get("bytesBase64")).isEqualTo(RAW_BASE64);
        assertThat(assertInstanceOf(Number.class, rawPart.get("byteSize")).intValue())
                .isEqualTo(RAW_TEXT.getBytes(StandardCharsets.UTF_8).length);
        assertThat(rawPart.get("filename")).isEqualTo("note.txt");
        assertThat(rawPart.get("mediaType")).isEqualTo("text/plain");

        Map<String, Object> urlPart = deliveredParts.get(2);
        assertThat(urlPart.get("url")).isEqualTo(URL_VALUE);
        assertThat(urlPart.get("filename")).isEqualTo("id-card.png");
        assertThat(urlPart.get("mediaType")).isEqualTo("image/png");
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // 装配：caller = EdpaExtHandler(ReActAgent + call_versatile + rail + stub 模型)
    // 方案 2：manifest 渲染从 runtime 移至 engine 侧，由 EdpaExtHandler 覆盖
    // executeAgent* 前装饰 inputs.query，runtime 仅透传 run_context.request_parts。
    // ═══════════════════════════════════════════════════════════════════════════

    @SpringBootConfiguration
    @EnableAutoConfiguration(exclude = EdpEngineConfiguration.class)
    @ComponentScan(basePackages = {"com.openjiuwen.service.app.controller", "com.openjiuwen.service.app.lifecycle"})
    static class CallerRuntimeApplication {
        /**
         * 内存版统一 Redis 客户端（FEAT-053：五条存储路径无本地降级，
         * 自包含 E2E 以测试替身满足统一装配的 fail-fast 前置）。
         *
         * @return 统一接口测试替身
         */
        @Bean
        RuntimeRedisClient runtimeRedisClient() {
            return new EdpaFakeRedisClient();
        }

        /**
         * 装配 caller 侧 handler：ReActAgent 挂载 call_versatile 工具、委托 rail 与脚本化 stub 模型。
         *
         * @return 包裹 ReActAgent 的 EdpaExtHandler
         */
        @Bean
        @Primary
        AgentHandler callerHandler() {
            com.openjiuwen.core.singleagent.schema.AgentCard card =
                    com.openjiuwen.core.singleagent.schema.AgentCard.builder().id("attachref-caller")
                            .name("attachref-caller").description("attachment-ref delegation caller").build();
            ReActAgent agent = new ReActAgent(card);
            Model.registerFactory(new StubModelFactory());
            agent.setLlm(new Model(ModelClientConfig.builder().clientId(PROVIDER).clientProvider(PROVIDER)
                    .apiKey("test-key").apiBase("http://localhost:0").verifySsl(false).build(),
                    ModelRequestConfig.builder().modelName("stub-model").build()));
            agent.getAbilityManager().add(CallVersatileTool.build().getCard());
            agent.registerRail(new VersatileDelegateRail(null, null, new ToolDataChannel(), null, null, null, null,
                    null, null, null));
            return new EdpaExtHandler(agent);
        }
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration(exclude = EdpEngineConfiguration.class)
    @ComponentScan(basePackages = {"com.openjiuwen.service.app.controller", "com.openjiuwen.service.app.lifecycle"})
    static class CalleeRuntimeApplication {
        /**
         * 内存版统一 Redis 客户端（FEAT-053：满足统一装配 fail-fast 前置，见 caller 侧同名 Bean）。
         *
         * @return 统一接口测试替身
         */
        @Bean
        RuntimeRedisClient redisClient() {
            return new EdpaFakeRedisClient();
        }

        /**
         * 装配 callee 侧 handler：捕获出站送达的 ServeRequest 供断言。
         *
         * @return 捕获型 AgentHandler
         */
        @Bean
        @Primary
        AgentHandler calleeHandler() {
            return new CapturingCalleeHandler();
        }
    }

    /**
     * 模型工厂：装配脚本化模型客户端（见 {@link StubAttachmentRefClient}）。
     */
    private static final class StubModelFactory implements Model.ModelClientFactory {
        @Override
        public String providerName() {
            return PROVIDER;
        }

        @Override
        public BaseModelClient create(ModelRequestConfig modelConfig, ModelClientConfig clientConfig) {
            return new StubAttachmentRefClient(modelConfig, clientConfig);
        }
    }

    /**
     * 脚本化模型客户端：首轮观察 user query（含附件 manifest）后发 call_versatile 工具调用
     * （attachments 携带 attachmentRef 引用而非 base64）；看到工具结果后返回最终答案。
     */
    private static final class StubAttachmentRefClient extends BaseModelClient {
        StubAttachmentRefClient(ModelRequestConfig modelConfig, ModelClientConfig clientConfig) {
            super(modelConfig, clientConfig);
        }

        @Override
        public AssistantMessage invoke(Object messages, Object tools, Float temperature, Float topP,
                String model, Integer maxTokens, String stop, BaseOutputParser outputParser, Float timeout,
                Map<String, Object> kwargs) {
            List<Map<String, Object>> converted = new ArrayList<>(convertMessagesToDict(messages));
            boolean hasToolResult = converted.stream()
                    .anyMatch(message -> "tool".equals(String.valueOf(message.get("role"))));
            if (hasToolResult) {
                return new AssistantMessage("委派完成：远端结果已收到并归一化。");
            }
            for (Map<String, Object> message : converted) {
                if ("user".equals(String.valueOf(message.get("role")))) {
                    SEEN_USER_CONTENT.set(String.valueOf(message.get("content")));
                }
            }
            // 模拟 LLM 依据 manifest 填写 attachments：raw 用 attachmentRef 引用，url 原样
            String args = "{\"query_description\":\"分析用户上传的附件并给出结论\","
                    + "\"query_intent\":\"attachment_analysis\","
                    + "\"attachments\":["
                    + "{\"kind\":\"raw\",\"attachmentRef\":1,\"filename\":\"note.txt\","
                    + "\"mediaType\":\"text/plain\"},"
                    + "{\"kind\":\"url\",\"url\":\"" + URL_VALUE + "\",\"filename\":\"id-card.png\","
                    + "\"mediaType\":\"image/png\"}]}";
            ToolCall toolCall = ToolCall.builder().id("call-attachref-1").type("function")
                    .name("call_versatile").arguments(args).index(0).build();
            return AssistantMessage.builder().role("assistant").content("").toolCalls(List.of(toolCall))
                    .build();
        }

        @Override
        public Iterator<AssistantMessageChunk> stream(Object messages, Object tools, Float temperature,
                Float topP, String model, Integer maxTokens, String stop, BaseOutputParser outputParser,
                Float timeout, Map<String, Object> kwargs) {
            throw new UnsupportedOperationException("stream not used in this test");
        }

        @Override
        public ImageGenerationResponse generateImage(List<UserMessage> a, String b, String c, String d, int e,
                boolean isF, boolean isG, int h, Map<String, Object> i) {
            throw new UnsupportedOperationException();
        }

        @Override
        public AudioGenerationResponse generateSpeech(List<UserMessage> a, String b, String c, String d,
                Map<String, Object> e) {
            throw new UnsupportedOperationException();
        }

        @Override
        public VideoGenerationResponse generateVideo(List<UserMessage> a, String b, String c, String d,
                String e, String f, int g, boolean isH, boolean isI, String j, Integer k,
                Map<String, Object> l) {
            throw new UnsupportedOperationException();
        }
    }

    /**
     * 捕获被调方收到的 ServeRequest，供测试断言出站附件 parts。
     */
    private static final class CapturingCalleeHandler implements AgentHandler {
        @Override
        public QueryResponse query(ServeRequest request) {
            CALLEE_RECEIVED.add(request);
            return new QueryResponse(Map.of("role", "assistant", "content", "callee received attachments"),
                    request.getConversationId());
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            QueryResponse response = query(request);
            observer.onNext(new com.openjiuwen.service.spec.dto.QueryChunk(
                    com.openjiuwen.service.spec.dto.QueryChunk.TYPE_CHUNK, String.valueOf(response.getResult())));
            observer.onComplete();
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // HTTP / A2A 基础设施（对齐 DualRuntimePartsIntegrationTest）
    // ═══════════════════════════════════════════════════════════════════════════

    @org.junit.jupiter.api.AfterEach
    void stopCallee() {
        if (callee != null) {
            callee.close();
        }
        agentHandler.stop();
    }

    private String postA2a(Map<String, Object> body) throws IOException, InterruptedException {
        java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create("http://127.0.0.1:" + callerPort + "/a2a/"))
                .header("Content-Type", "application/json")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(toJson(body))).build();
        java.net.http.HttpResponse<String> response = java.net.http.HttpClient.newHttpClient()
                .send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("A2A SendMessage HTTP status").isEqualTo(200);
        return response.body();
    }

    private String toJson(Map<String, Object> body) {
        try {
            return mapper.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private String taskId(String responseBody) throws Exception {
        Map<String, Object> body = mapper.readValue(responseBody, Map.class);
        Map<String, Object> result = assertInstanceOf(Map.class, body.get("result"));
        assertThat(result).as("SendMessage must return a task").isNotNull();
        if (result.containsKey("task")) {
            Map<?, ?> task = assertInstanceOf(Map.class, result.get("task"));
            return String.valueOf(task.get("id"));
        }
        return String.valueOf(result.get("id"));
    }

    private Task awaitCompletedTask(String taskId) throws Exception {
        long deadline = System.currentTimeMillis() + 30_000L;
        String lastObserved = "<missing>";
        while (System.currentTimeMillis() < deadline) {
            Task task = taskStore.get(taskId);
            if (task != null && task.status() != null && task.status().state() == TaskState.TASK_STATE_COMPLETED) {
                return task;
            }
            lastObserved =
                    task == null || task.status() == null ? "<missing>" : String.valueOf(task.status().state());
            Thread.sleep(100);
        }
        throw new AssertionError("parent task did not complete: " + taskId + ", lastObserved=" + lastObserved);
    }

    private static Map<String, Object> rpc(String method, Object id, Map<String, Object> params) {
        return Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params);
    }

    private int calleePort() {
        return callee.getEnvironment().getProperty("local.server.port", Integer.class);
    }

    private static org.a2aproject.sdk.spec.AgentCard a2aCard(int port) {
        String url = "http://127.0.0.1:" + port + "/a2a";
        return org.a2aproject.sdk.spec.AgentCard.builder().name(VersatileDelegateRail.REMOTE_AGENT_NAME)
                .description("callee").provider(new AgentProvider("", "")).version("1.0")
                .capabilities(new AgentCapabilities(false, false, false, List.of()))
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of())
                .securitySchemes(Collections.emptyMap()).securityRequirements(List.of())
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", url, null, "1.0"))).url(url)
                .preferredTransport("JSONRPC").additionalInterfaces(List.of()).build();
    }
}
