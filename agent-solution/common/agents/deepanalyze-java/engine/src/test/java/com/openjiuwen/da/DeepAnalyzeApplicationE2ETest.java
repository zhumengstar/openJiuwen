/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.config.DaInitResult;
import com.openjiuwen.da.config.DaPromptAssemblyProducts;
import com.openjiuwen.da.handler.DaAgentHandler;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentFactory;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * DA 宿主 E2E 测试（EDP 模式）：完整 Spring 上下文 + 随机端口 Web 容器，
 * 验证 runtime 兼容性——单 AgentHandler Bean 挂载、per-Task 工厂装配、
 * Agent Card 端点可达且内容真实、装配线关闭态 opt-in 红线。
 *
 * <p>外部依赖全部经属性覆盖隔离：模型 backend 为不可达假三键（不发起模型调用）、
 * checkpointer=in_memory（免 Redis）、sandbox/SkillHub 运行期访问关闭。</p>
 *
 * @since 0.1.1
 */
@SpringBootTest(classes = DeepAnalyzeApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"deepanalyze.model.backend.client_provider=openai",
                "deepanalyze.model.backend.api_key=e2e-test-key",
                "deepanalyze.model.backend.base_url=http://127.0.0.1:9",
                "openjiuwen.service.middleware.checkpointer.type=in_memory",
                "openjiuwen.service.external.sandbox.enabled=false",
                "openjiuwen.service.middleware.skillhub.runtime-access.enabled=false"})
class DeepAnalyzeApplicationE2ETest {
    @Autowired
    private ApplicationContext applicationContext;

    @LocalServerPort
    private int port;

    @Test
    void contextStarts_singleDaAgentHandlerMounted() {
        // Given / When：上下文已启动
        // Then：单 AgentHandler Bean 且为 DaAgentHandler（单实例单 Handler 约束）
        assertThat(applicationContext.getBeanNamesForType(AgentHandler.class)).hasSize(1);
        assertThat(applicationContext.getBean(AgentHandler.class)).isInstanceOf(DaAgentHandler.class);
    }

    @Test
    void contextStarts_perTaskFactoryAndInitResultAssembled() {
        // Given / When
        // Then：per-Task 工厂与初始化产物 Bean 均已装配
        assertThat(applicationContext.getBean(AgentFactory.class)).isNotNull();
        DaInitResult initResult = applicationContext.getBean(DaInitResult.class);
        assertThat(initResult.getDeepAgent().isInitialized()).isTrue();
        assertThat(initResult.getAgentCard().getId()).isEqualTo("deepanalyze-agent");
    }

    @Test
    void agentCardEndpoint_reachableAndTruthful() throws Exception {
        // Given / When
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/.well-known/agent-card.json"))
                .timeout(Duration.ofSeconds(10)).GET().build();
        HttpResponse<String> response =
                client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        // Then：端点可达，name 与 spring.application.name 一致，声明的 skill 在列表中
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("deepanalyze-agent").contains("da-analysis");
    }

    @Test
    void assemblyOffState_systemPromptHasBaseWithoutClauseText() {
        // Given：两条装配线开关默认关闭
        DaPromptAssemblyProducts products = applicationContext.getBean(DaPromptAssemblyProducts.class);
        DaInitResult initResult = applicationContext.getBean(DaInitResult.class);
        // When / Then：无成品产出；systemPrompt 含迁移基础段落但不含任何条款文本（opt-in 红线）
        assertThat(products.compressionPrompt()).isEmpty();
        assertThat(products.systemPrompt()).isEmpty();
        String systemPrompt = initResult.getDeepAgentConfig().getSystemPrompt();
        assertThat(systemPrompt).contains("你是 DeepAnalyze").contains("技能动态发现指引");
        assertThat(systemPrompt).doesNotContain("零幻觉底线");
    }
}
