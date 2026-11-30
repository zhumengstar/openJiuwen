/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.interaction.ConversationInteractionPublisher;
import com.moaagent.agent.planning.StagePlanningRail;
import com.moaagent.agent.routing.IntentRoutingRail;
import com.moaagent.runtime.orchestration.MoaOrchestrationProperties;
import com.moaagent.runtime.orchestration.MoaProperties;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 冒烟：dummy LLM（api-base 指向不可达端口，仅装配不调用）下上下文可起，
 * AgentHandler 唯一且直接使用 runtime 实现，StagePlanningRail 和业务配置完成装配，
 * AgentCoreExtAutoConfiguration 的 RemoteA2aToolInstaller bean 存在。
 * 启用 OTel，验证实际运行依赖能够装配 exporter 与 SDK，防止 BOM 降级导致链接错误。
 *
 * @since 0.1.0
 */
@SpringBootTest(classes = MoaApplication.class,
        properties = {
                "openjiuwen.service.llm.provider=OpenAI",
                "openjiuwen.service.llm.api-key=dummy",
                "openjiuwen.service.llm.api-base=http://127.0.0.1:9",
                "openjiuwen.service.llm.model-name=dummy",
                "moa.orchestration.arbitration-timeout=30s",
                "openjiuwen.service.otel.enabled=true"})
class BootSmokeTest {
    @Autowired
    private ApplicationContext context;

    @Autowired
    private AgentHandler handler;

    @Test
    void contextBootsWithOnlyMoaHandlerAndStagePlanning() {
        assertThat(context.getEnvironment().getProperty("openjiuwen.service.a2a.remote-agents[0].name"))
                .isNull();
        assertThat(handler).isExactlyInstanceOf(
                com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler.class);
        assertThat(context.getBeansOfType(AgentHandler.class)).hasSize(1);
        assertThat(context.getBeansOfType(ConversationInteractionPublisher.class)).hasSize(1);
        assertThat(context.getBeansOfType(StagePlanningRail.class)).hasSize(1);
        assertThat(context.getBeansOfType(IntentRoutingRail.class)).hasSize(1);
        assertThat(ReflectionTestUtils.getField(context.getBean(IntentRoutingRail.class), "planning"))
                .isSameAs(context.getBean(StagePlanningRail.class));
        assertThat(context.getBeansOfType(com.moaagent.agent.routing.recognition.IntentRecognition.class)).hasSize(1);
        assertThat(context.getBean(com.moaagent.agent.routing.recognition.IntentRecognition.class))
                .isExactlyInstanceOf(com.moaagent.agent.routing.recognition.PackIntentRecognition.class);
        assertThat(context.getBeansOfType(com.moaagent.agent.routing.arbitration.IntentArbitration.class)).hasSize(1);
        assertThat(context.getBean(com.moaagent.agent.routing.cardinality.TaskCardinalityAnalysis.class))
                .isInstanceOf(com.moaagent.agent.routing.cardinality.ModelTaskCardinalityAnalysis.class);
        assertThat(context.getBean(MoaOrchestrationProperties.class).arbitrationTimeout()).isEqualTo(java.time.Duration
                .ofSeconds(30));
        assertThat(context.getBean(MoaProperties.class)).isNotNull();
        assertThat(context.getBean(MoaOrchestrationProperties.class).candidatePack())
                .isEqualTo("classpath:candidates/empty.yaml");
        assertThat(context.getBean(com.moaagent.agent.discovery.CandidatePack.class).cards()).isEmpty();
        assertThat(context.getBeanNamesForType(
                com.openjiuwen.service.adapters.agentcore.ext.external.RemoteA2aToolInstaller.class))
                .isNotEmpty();
    }
}
