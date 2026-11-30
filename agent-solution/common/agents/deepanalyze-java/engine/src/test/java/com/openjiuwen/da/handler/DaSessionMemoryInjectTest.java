/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.handler;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.singleagent.prompts.SystemPromptBuilder;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.da.compat.DaRunParamMapper;
import com.openjiuwen.da.estimation.DaComplexityEstimator;
import com.openjiuwen.da.security.DaFileWhitelistValidator;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.service.spec.dto.ServeRequest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * 会话记忆消费通道测试（建档半段 DaAgentHandler + 投递半段 DaSessionMemoryRail）：
 * 建档按 metadata 键与 conversationId；投递由 rail 对 init 绑定的执行 Agent
 * 提示词构建器先删后加（per-Task 语义——注入落在回调当前 Agent 而非模板）；
 * afterInvoke 销档防泄漏。
 *
 * @since 0.1.4
 */
class DaSessionMemoryInjectTest {
    private static final String CONVERSATION_ID = "conv-memory-test";
    private static final String SECTION_NAME = "session-memory";

    @AfterEach
    void cleanRegistry() {
        DaSessionMemoryRegistry.unregister(CONVERSATION_ID);
    }

    @Test
    void injectSessionMemory_memoryPresent_registersUnderConversationId() {
        // Given
        DaAgentHandler handler = newHandler();
        ServeRequest request = newRequest("memory-text");
        // When
        handler.injectSessionMemory(request);
        // Then
        assertThat(DaSessionMemoryRegistry.resolve(CONVERSATION_ID)).contains("memory-text");
    }

    @Test
    void injectSessionMemory_blankMemory_unregisters() {
        // Given：先建档，再以空白记忆请求进入
        DaAgentHandler handler = newHandler();
        handler.injectSessionMemory(newRequest("memory-a"));
        // When
        handler.injectSessionMemory(newRequest("   "));
        // Then
        assertThat(DaSessionMemoryRegistry.resolve(CONVERSATION_ID)).isEmpty();
    }

    @Test
    void injectSessionMemory_nonStringMemory_unregisters() {
        // Given
        DaAgentHandler handler = newHandler();
        handler.injectSessionMemory(newRequest("memory-a"));
        ServeRequest request = new ServeRequest();
        request.setConversationId(CONVERSATION_ID);
        request.getMetadata().put(DaRunParamMapper.META_SESSION_MEMORY, 42);
        // When
        handler.injectSessionMemory(request);
        // Then
        assertThat(DaSessionMemoryRegistry.resolve(CONVERSATION_ID)).isEmpty();
    }

    @Test
    void beforeInvoke_memoryRegistered_sectionAddedToBoundAgent() {
        // Given：rail 绑定执行 Agent（per-Task 语义的注入落点）
        DeepAgent deepAgent = createAgent();
        try {
            DaSessionMemoryRail rail = mountRail(deepAgent);
            DaSessionMemoryRegistry.register(CONVERSATION_ID, "上次分析结论：销售额下滑");
            // When
            rail.beforeInvoke(invokeCtx());
            // Then
            assertThat(promptBuilder(deepAgent).getSection(SECTION_NAME)).isPresent();
            assertThat(promptBuilder(deepAgent).getSection(SECTION_NAME).orElseThrow().render("cn"))
                    .contains("上次分析结论：销售额下滑");
        } finally {
            deepAgent.destroy();
        }
    }

    @Test
    void beforeInvoke_noMemory_sectionRemovedFromBoundAgent() {
        // Given：先注入，再销档模拟下一任务无记忆
        DeepAgent deepAgent = createAgent();
        try {
            DaSessionMemoryRail rail = mountRail(deepAgent);
            DaSessionMemoryRegistry.register(CONVERSATION_ID, "memory-a");
            rail.beforeInvoke(invokeCtx());
            assertThat(promptBuilder(deepAgent).getSection(SECTION_NAME)).isPresent();
            DaSessionMemoryRegistry.unregister(CONVERSATION_ID);
            // When
            rail.beforeInvoke(invokeCtx());
            // Then：段落移除，上一任务记忆不残留
            assertThat(promptBuilder(deepAgent).getSection(SECTION_NAME)).isEmpty();
        } finally {
            deepAgent.destroy();
        }
    }

    @Test
    void beforeInvoke_secondTask_overwritesPreviousContent() {
        // Given
        DeepAgent deepAgent = createAgent();
        try {
            DaSessionMemoryRail rail = mountRail(deepAgent);
            DaSessionMemoryRegistry.register(CONVERSATION_ID, "memory-a");
            rail.beforeInvoke(invokeCtx());
            // When：同会话下一任务回读到新记忆（现读不缓存）
            DaSessionMemoryRegistry.register(CONVERSATION_ID, "memory-b");
            rail.beforeInvoke(invokeCtx());
            // Then
            String rendered = promptBuilder(deepAgent).getSection(SECTION_NAME).orElseThrow().render("en");
            assertThat(rendered).contains("memory-b").doesNotContain("memory-a");
        } finally {
            deepAgent.destroy();
        }
    }

    @Test
    void afterInvoke_registeredEntry_unregistered() {
        // Given
        DeepAgent deepAgent = createAgent();
        try {
            DaSessionMemoryRail rail = mountRail(deepAgent);
            DaSessionMemoryRegistry.register(CONVERSATION_ID, "memory-a");
            // When
            rail.afterInvoke(invokeCtx());
            // Then
            assertThat(DaSessionMemoryRegistry.resolve(CONVERSATION_ID)).isEmpty();
        } finally {
            deepAgent.destroy();
        }
    }

    private static DaAgentHandler newHandler() {
        return new DaAgentHandler(new Object(), new DaComplexityEstimator(3, 8, 15),
                new DaFileWhitelistValidator(List.of()), false, false);
    }

    private static ServeRequest newRequest(String memory) {
        ServeRequest request = new ServeRequest();
        request.setConversationId(CONVERSATION_ID);
        request.getMetadata().put(DaRunParamMapper.META_SESSION_MEMORY, memory);
        return request;
    }

    private static DaSessionMemoryRail mountRail(DeepAgent deepAgent) {
        DaSessionMemoryRail rail = new DaSessionMemoryRail();
        deepAgent.getAgent().registerRail(rail).toCompletableFuture().join();
        return rail;
    }

    private static AgentCallbackContext invokeCtx() {
        InvokeInputs inputs = new InvokeInputs();
        inputs.setConversationId(CONVERSATION_ID);
        inputs.setQuery("q");
        return AgentCallbackContext.builder().inputs(inputs).build();
    }

    private static SystemPromptBuilder promptBuilder(DeepAgent deepAgent) {
        return deepAgent.getAgent().getSystemPromptBuilder();
    }

    private static DeepAgent createAgent() {
        AgentCard card = AgentCard.builder().id("da-memory-test").name("da-memory-test").build();
        DeepAgent agent = HarnessFactory.createDeepAgent(card, DeepAgentConfig.builder().build(), null);
        agent.ensureInitialized();
        return agent;
    }
}
