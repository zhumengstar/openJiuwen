/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 简报装配的<b>接线</b>锁：research() 喂给模型的必须是拼接后的简报
 * （researcherPrompt/writerPrompt），不是裸 topic。
 *
 * <p>为什么单列：既有锁全部是对纯函数文本的断言（researcherPromptCarriesMaterialContract
 * 等），不观测装配副作用——把 research() 里的 {@code researcherPrompt(topic)} 改成裸
 * {@code topic}，全套件照绿（「测了类、没测接线」）。本测试走完整链路：
 * research() → buildRoleAgent → 模型客户端 → OpenAI 协议请求体，用本地 stub 端点
 * 捕获<b>真实请求</b>的 messages 内容——纯函数替换/装配断线都会在此变红。
 *
 * <p>stub 恒回纯文本 completion（无 tool_calls）——相位一轮即收束，不触真实网络。
 */
@org.junit.jupiter.api.parallel.ResourceLock("smartresearch.process-global-tool-registry")
class SmartResearchPromptWiringTest {
    @TempDir
    Path work;

    private HttpServer server;
    private HttpServer verifierServer;
    private final List<String> requestBodies = new CopyOnWriteArrayList<>();
    private final List<String> verifierRequestBodies = new CopyOnWriteArrayList<>();

    /**
     * 启动主/verifier 两个捕获型 stub 端点。
     *
     * @throws IOException 端点创建失败
     */
    @BeforeEach
    void startStub() throws IOException {
        server = startCaptureStub(requestBodies);
        verifierServer = startCaptureStub(verifierRequestBodies);
    }

    /**
     * 捕获型 stub 端点（主/verifier 复用同一实现——探针响应形状只此一份）：
     * {@code __probe_tool__} 探针请求回 tool_calls，其余回纯文本 completion。
     *
     * @param sink 请求体捕获列表
     * @return 已启动的本地 HttpServer
     * @throws IOException 端点创建失败
     */
    private static HttpServer startCaptureStub(final List<String> sink) throws IOException {
        HttpServer stub = HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/", (HttpExchange exchange) -> {
            String body = "";
            if ("POST".equals(exchange.getRequestMethod())) {
                body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                sink.add(body);
            }
            String resp;
            if (body.contains("__probe_tool__")) {
                resp = "{\"id\":\"stub\",\"object\":\"chat.completion\",\"choices\":["
                        + "{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":null,"
                        + "\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\","
                        + "\"function\":{\"name\":\"__probe_tool__\",\"arguments\":\"{}\"}}]},"
                        + "\"finish_reason\":\"tool_calls\"}],"
                        + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}";
            } else {
                resp = "{\"id\":\"stub\",\"object\":\"chat.completion\",\"choices\":["
                        + "{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                        + "\"finish_reason\":\"stop\"}],"
                        + "\"usage\":{\"prompt_tokens\":1,\"completion_tokens\":1,\"total_tokens\":2}}";
            }
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
            exchange.close();
        });
        stub.start();
        return stub;
    }

    @AfterEach
    void stopStubAndClearTools() {
        server.stop(0);
        verifierServer.stop(0);
        for (String id : SmartResearchBridge.ALL_TOOL_IDS) {
            com.openjiuwen.core.runner.Runner.resourceMgr().removeTool(id,
                    null, com.openjiuwen.core.runner.base.TagMatchStrategy.ANY, true);
        }
    }

    /**
     * 简报接线主断言：research() 喂给模型的必须是拼接后的简报。
     *
     * @throws Exception research 或断言失败
     */
    @Test
    void researchFeedsComposedBriefsNotBareTopic() throws Exception {
        SmartResearch sr = SmartResearch.builder()
                .apiKey("dummy")
                .apiBase("http://127.0.0.1:" + server.getAddress().getPort())
                .searchApiKey("dummy")
                .model("stub-model")
                .work(work)
                .build();
        sr.research("ARM 处理器架构对比");

        assertThat(requestBodies)
                .as("stub 端点应至少收到 researcher 与 writer 两次相位请求").isNotEmpty();
        boolean researcherBriefReachedModel = false;
        boolean writerBriefReachedModel = false;
        for (String body : requestBodies) {
            if (body.contains("素材契约") && body.contains("独立来源")) {
                researcherBriefReachedModel = true;
            }
            if (body.contains("已核查笔记如下")) {
                writerBriefReachedModel = true;
            }
        }
        assertThat(researcherBriefReachedModel)
                .as("researcher 简报（素材契约/独立来源锚）必须真实到达模型请求体——"
                        + "research() 改喂裸 topic 在此红").isTrue();
        assertThat(writerBriefReachedModel)
                .as("writer 简报（已核查笔记如下锚）必须真实到达模型请求体").isTrue();
    }

    /**
     * verifier 传参链路锁：配置三参齐全的 verifier 后，research() 的 VERIFIER 相位
     * 必须真的打到 verifier 端点（peekLlm 装配锁只护 wireModel 半边——research()
     * 给 phase() 第三参传 null 时装配锁照绿，异构核查名存实亡）。
     *
     * @throws Exception 执行失败
     */
    @Test
    void verifierPhaseHitsVerifierEndpointWhenConfigured() throws Exception {
        SmartResearch sr = SmartResearch.builder()
                .apiKey("dummy")
                .apiBase("http://127.0.0.1:" + server.getAddress().getPort())
                .searchApiKey("dummy")
                .model("stub-model")
                .verifier("v-model", "v-key",
                        "http://127.0.0.1:" + verifierServer.getAddress().getPort())
                .work(work)
                .build();
        sr.research("ARM 处理器架构对比");

        boolean verifierPromptReachedVerifierEndpoint = false;
        for (String body : verifierRequestBodies) {
            if (body.contains("你的角色：verifier")) {
                verifierPromptReachedVerifierEndpoint = true;
            }
        }
        assertThat(verifierRequestBodies)
                .as("verifier 端点应收到 VERIFIER 相位请求（research() 第三参传 null 在此红）")
                .isNotEmpty();
        assertThat(verifierPromptReachedVerifierEndpoint)
                .as("verifier 相位简报（角色指令锚）必须到达 verifier 端点").isTrue();
    }

    /**
     * 执行失败（env-gated stub 路径）。
     *
     * @throws Exception 执行失败
     */
    @Test
    void modelNeverSeesBareTopicAsWholePrompt() throws Exception {
        SmartResearch sr = SmartResearch.builder()
                .apiKey("dummy")
                .apiBase("http://127.0.0.1:" + server.getAddress().getPort())
                .searchApiKey("dummy")
                .model("stub-model")
                .work(work)
                .build();
        sr.research("ARM 处理器架构对比");

        for (int i = 0; i < requestBodies.size(); i++) {
            assertThat(requestBodies.get(i))
                    .as("请求 %d：裸 topic 不得作为整段 user 消息（简报拼接断线的最小形态）", i)
                    .doesNotContain("\"content\":\"ARM 处理器架构对比\"");
        }
    }
}