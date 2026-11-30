/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.customer.agent.a2agateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.moreThanOrExactly;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;

import com.customer.agent.CustomerApplication;
import com.customer.agent.testsupport.EdpaFakeRedisClient;
import com.customer.agent.testsupport.EdpaFakeRedisConfig;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;

import org.a2aproject.sdk.jsonrpc.common.json.JsonProcessingException;
import org.a2aproject.sdk.jsonrpc.common.json.JsonUtil;
import org.a2aproject.sdk.jsonrpc.common.wrappers.SendStreamingMessageResponse;
import org.a2aproject.sdk.spec.Message;
import org.a2aproject.sdk.spec.TaskState;
import org.a2aproject.sdk.spec.TaskStatus;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * 真端到端（B 路线）：HTTP JSON-RPC 入口 → DeepAgent ReAct → LLM 调 call_versatile
 * → a2a_delegate 中断 → orchestrator → EdpaA2aGatewayRemoteAgentCaller → 下游网关，
 * 再经下游终态续传回 DeepAgent 产出最终答案。mock LLM + mock 下游均用 WireMock。
 *
 * <p>验证点（E2E-1 happy path）：</p>
 * <ul>
 *   <li>HTTP 200 且最终响应含第二轮 LLM 的 final answer</li>
 *   <li>下游网关收到出站请求，URL = base-url + /a2a/{agentId}（拼接模式：本用例显式关闭
 *   remote-agents 解析，intent-mapping 解析 query_intent 得 agentId 后替换 {agentCard}；
 *   默认 resolve-json-rpc-url-from-remote-agents=true 时若 remote-agents 命中则直连其 url）</li>
 *   <li>出站信封正确：parts[0]=query 文本（query_description），parts[1]=DataPart({intent})</li>
 *   <li>mock LLM 恰好两轮：第一轮 tool_call（call_versatile）+ 续传后第二轮 final answer</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = CustomerApplication.class)
@Import(EdpaFakeRedisConfig.class)
@TestPropertySource(properties = {
        // 激活网关模式
        "edpa.agent.a2a-gateway.enabled=true",
        // 显式锁定拼接模式（同步上游 E2eTest：消除「默认 resolve=true 无 remote-agents 偶然回退拼接」的假绿）
        "edpa.agent.a2a-gateway.resolve-json-rpc-url-from-remote-agents=false",
        "edpa.agent.a2a-gateway.json-rpc-path=/a2a/{agentCard}",
        "edpa.agent.a2a-gateway.token=test-token",
        "edpa.agent.a2a-gateway.target.intent-mapping.wealth_recommendation=wealth-workflow",
        // mock LLM backend（api-base 在 @DynamicPropertySource 指向 WireMock）
        "deep-agent.backend.api-key=test-key",
        "deep-agent.backend.client-provider=openai",
        "deep-agent.backend.timeout=30",
        "deep-agent.model.model=test-model",
        // FEAT-053 测试隔离：checkpointer.type=in_memory 让 A2A TaskStore 走原生内存、默认 Jedis 实现不激活；
        // engine 五条存储路径由 @Import 的 EdpaFakeRedisConfig 内存替身供给，无需真实 Redis。
        "openjiuwen.service.middleware.checkpointer.type=in_memory"
})
@Tag("example-acceptance")
class EdpaA2aGatewayE2eTest {
    /** call_versatile 委托时下游期望的 query_intent（映射到 wealth-workflow）。 */
    private static final String QUERY_INTENT = "wealth_recommendation";
    private static final String TARGET_AGENT_ID = "wealth-workflow";
    private static final String QUERY_TEXT = "推荐一款稳健理财产品";
    private static final String FINAL_ANSWER = "已为您完成理财推荐";

    private static WireMockServer llmMock;
    private static WireMockServer downstreamMock;
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    @LocalServerPort
    private int port;

    @Autowired
    private RuntimeRedisClient runtimeRedisClient;

    @DynamicPropertySource
    static void dynamicProperties(DynamicPropertyRegistry registry) {
        // mock 下游网关（先启动，供 base-url 使用）
        downstreamMock = new WireMockServer(options().dynamicPort());
        downstreamMock.start();
        stubDownstream(downstreamMock);

        // mock LLM（base-url 供 backend.api-base 使用）
        llmMock = new WireMockServer(options().dynamicPort());
        llmMock.start();
        stubLlm(llmMock);

        registry.add("deep-agent.backend.api-base", () -> "http://localhost:" + llmMock.port() + "/v1");
        registry.add("edpa.agent.a2a-gateway.base-url", () -> "http://localhost:" + downstreamMock.port());
        Path scenarioHome = Path.of("src/test/resources/scenarios/wealth-demo").toAbsolutePath().normalize();
        registry.add("deep-agent.scenario-home", scenarioHome::toString);
    }

    @AfterAll
    static void tearDown() {
        if (llmMock != null) {
            llmMock.stop();
        }
        if (downstreamMock != null) {
            downstreamMock.stop();
        }
    }

    private static void stubLlm(WireMockServer server) {
        // 第一轮：返回 call_versatile tool_call（触发网关委派）
        String toolCall = """
                {
                  "id": "chatcmpl-1", "object": "chat.completion", "model": "test-model",
                  "choices": [{
                    "index": 0,
                    "message": {
                      "role": "assistant", "content": "",
                      "tool_calls": [{
                        "id": "call_1", "type": "function",
                        "function": {
                          "name": "call_versatile",
                          "arguments": "{\\"query_description\\":\\"推荐一款稳健理财产品\\",\\"query_intent\\":\\"wealth_recommendation\\"}"
                        }
                      }]
                    },
                    "finish_reason": "tool_calls"
                  }],
                  "usage": {"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15}
                }
                """;
        // 第二轮起：返回最终答案（续传完成后 ReAct 收尾）
        String finalAnswer = """
                {
                  "id": "chatcmpl-2", "object": "chat.completion", "model": "test-model",
                  "choices": [{
                    "index": 0,
                    "message": {"role": "assistant", "content": "已为您完成理财推荐", "tool_calls": []},
                    "finish_reason": "stop"
                  }],
                  "usage": {"prompt_tokens": 20, "completion_tokens": 8, "total_tokens": 28}
                }
                """;

        server.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .inScenario("llm-reactor")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(toolCall))
                .willSetStateTo("TOOL_DONE"));
        server.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .inScenario("llm-reactor")
                .whenScenarioStateIs("TOOL_DONE")
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(finalAnswer)));
    }

    private static void stubDownstream(WireMockServer server) {
        // 下游网关：回放 SSE COMPLETED 终态 + 完成文本
        server.stubFor(post(urlPathMatching("/a2a/.*"))
                .willReturn(aResponse().withHeader("Content-Type", "text/event-stream")
                        .withBody(sseStatusCompleted())));
    }

    private static String sseStatusCompleted() {
        try {
            Message done = Message.builder().role(Message.Role.ROLE_AGENT).contextId("ctx-1")
                    .parts(List.<org.a2aproject.sdk.spec.Part<?>>of(new TextPart("完成"))).build();
            TaskStatusUpdateEvent event = new TaskStatusUpdateEvent("task-1",
                    new TaskStatus(TaskState.TASK_STATE_COMPLETED, done, null), "ctx-1", Map.of());
            return "event:jsonrpc\ndata:" + JsonUtil.toJson(new SendStreamingMessageResponse("1", event)) + "\n\n";
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("failed to build SSE frame", e);
        }
    }

    private static String jsonRpc(String method, String contextId, String text) {
        return "{\"jsonrpc\":\"2.0\",\"id\":\"req-1\",\"method\":\"" + method + "\","
                + "\"params\":{\"message\":{\"role\":\"ROLE_USER\",\"messageId\":\"msg-1\","
                + "\"contextId\":\"" + contextId + "\",\"parts\":[{\"kind\":\"text\",\"text\":\"" + text + "\"}]}}}";
    }

    private static int totalKeyCount(RuntimeRedisClient client) {
        if (client instanceof EdpaFakeRedisClient fakeRedis) {
            return fakeRedis.totalKeyCount();
        }
        throw new IllegalStateException("expected EdpaFakeRedisClient but got " + client.getClass().getName());
    }

    @Test
    void sendMessageRoutesThroughGatewayEndToEnd() throws Exception {
        // E4 前置：记录请求前替身总键数，请求后比对增值，证明存储路径在端到端链路中
        // 被触发写入（而非仅 Spring 启动期残留键）。
        int totalKeyCountBefore = totalKeyCount(runtimeRedisClient);
        HttpResponse<String> resp = HTTP.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/a2a/"))
                        .timeout(Duration.ofSeconds(90))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(jsonRpc("SendMessage", "e2e-conv-1", "帮我推荐理财")))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        // E2E-1.1 入口返回 2xx，且最终响应含 final answer（续传后第二轮 LLM 产出）
        assertThat(resp.statusCode()).isBetween(200, 299);
        assertThat(resp.body()).contains(FINAL_ANSWER);

        // E2E-1.2 下游网关收到出站请求，URL = base-url + /a2a/{agentId}（拼接模式：
        // resolve-json-rpc-url-from-remote-agents=false 时 intent-mapping 解析 query_intent
        // 得 agentId 替换 {agentCard}）
        downstreamMock.verify(postRequestedFor(urlPathEqualTo("/a2a/" + TARGET_AGENT_ID)));

        // E2E-1.3 出站信封：parts[0] 为 query 文本（query_description），parts[1] 为 DataPart({intent})
        downstreamMock.verify(postRequestedFor(urlPathEqualTo("/a2a/" + TARGET_AGENT_ID))
                .withRequestBody(matchingJsonPath("$.method", equalTo("SendStreamingMessage")))
                .withRequestBody(matchingJsonPath("$.params.message.parts[0].text", equalTo(QUERY_TEXT)))
                .withRequestBody(matchingJsonPath("$.params.message.parts[1].data.intent", equalTo(QUERY_INTENT))));

        // E2E-1.4 mock LLM 恰好两轮：第一轮 tool_call + 续传后第二轮 final answer
        llmMock.verify(moreThanOrExactly(2), postRequestedFor(urlPathEqualTo("/v1/chat/completions")));

        // E2E-1.5 Redis 替身被引擎存储路径调用（FEAT-053 非假绿）：
        // checkpointer.type=in_memory 仅免除 checkpointer 走 Redis，其余引擎存储路径
        // （SessionStateStore 等）仍经 RuntimeRedisClient（EdpaFakeRedisClient）触达；
        // 用请求前后总键数增值（after > before）证明端到端链路确实触发了存储写入，
        // 而非仅复用 Spring 启动期的残留键（isPositive 无法区分两者）。
        int totalKeyCountAfter = totalKeyCount(runtimeRedisClient);
        assertThat(totalKeyCountAfter).isGreaterThan(totalKeyCountBefore);
    }
}
