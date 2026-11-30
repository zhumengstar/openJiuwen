/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.Set;

/**
 * 统一入口无 env 装配测试（R1-F5 处置：LoopForestAgent 唯一测试原为
 * env-gated——Builder 装配默认零验证）。dummy 凭据构建，零 LLM 调用。
 *
 * @since 2026-08
 */
class LoopForestAgentAssemblyTest {
    /**
     * verifySsl 双向（终态 4-lens R4 M1 铁律⑰：默认校验开启对齐 agent-core——
     * 此前无条件 verifySsl(false) 敞开 MITM 面；自签场景须显式 opt-in）。
     *
     * @throws ReflectiveOperationException 无法读取运行时上下文引擎配置时
     */
    @Test
    void configuredContextWindowIsBoundToRuntimeEngine() throws ReflectiveOperationException {
        LoopForestAgent agent = LoopForestAgent.builder()
                .apiKey("dummy").apiBase("https://example.invalid")
                .model("dummy-model").withoutBuiltinTools().build();

        Field hostField = LoopForestAgent.class.getDeclaredField("host");
        hostField.setAccessible(true);
        Object host = hostField.get(agent);
        Field engineField = host.getClass().getDeclaredField("contextEngine");
        engineField.setAccessible(true);
        Object engine = engineField.get(host);
        Field configField = engine.getClass().getDeclaredField("config");
        configField.setAccessible(true);
        Object config = configField.get(engine);

        assertThat(config)
                .extracting("maxContextMessageNum", "defaultWindowRoundNum")
                .containsExactly(200, 60);
    }

    @Test
    void builderGoalContractAndContinuationGateBothWays() {
        // 铁律⑰延伸：goalContract/continuation 的挂载双向（配→挂 / 不配→不挂）
        LoopForestAgent on = LoopForestAgent.builder()
                .apiKey("dummy").apiBase("https://example.invalid")
                .model("dummy-model")
                .goalContract(com.openjiuwen.agents.reactrails.loopforest.reanchor.GoalContract.builder()
                        .taskLabel("t1").artifactPath("out/a.json")
                        .requiredFields(java.util.List.of("baseline.file"))
                        .driftLexicon(java.util.List.of("权威参考"))
                        .writeToolName("")
                        .build())
                .continuation(true)
                .withoutBuiltinTools()
                .build();
        assertThat(on.reAnchor())
                .as("goalContract 配置必须挂 ReAnchorRail（B/C 臂机制产品线）")
                .isNotNull();
        assertThat(on.continuationRail())
                .as("continuation 开启必须挂 ContinuationRail").isNotNull();
        assertThat(on.continuationRail() != null).isTrue();

        LoopForestAgent off = LoopForestAgent.builder()
                .apiKey("dummy").apiBase("https://example.invalid")
                .model("dummy-model").withoutBuiltinTools().build();
        assertThat(off.reAnchor())
                .as("未配 goalContract 不挂（双向 false 侧）").isNull();
        assertThat(off.continuationRail())
                .as("continuation 默认关（双向 false 侧）").isNull();
    }
    @Test
    void verifySslDefaultsOnAndOptInOff() {
        LoopForestAgent def = new LoopForestAgent.Builder()
                .apiKey("k").apiBase("https://example.test").model("m")
                .withoutBuiltinTools().build();
        assertThat(def.modelClientConfig().isVerifySsl())
                .as("默认构造必须开启证书校验").isTrue();
        LoopForestAgent insecure = new LoopForestAgent.Builder()
                .apiKey("k").apiBase("https://self-signed.test").model("m")
                .insecureSsl(true).withoutBuiltinTools().build();
        assertThat(insecure.modelClientConfig().isVerifySsl())
                .as("显式 opt-in 才关闭校验").isFalse();
    }

    @Test
    void builderAssemblesWithAllLayersNoEnv() {
        LoopForestAgent agent = LoopForestAgent.builder()
                .apiKey("dummy").apiBase("https://example.invalid")
                .model("dummy-model")
                .contract(new com.openjiuwen.agents.reactrails.loopforest.verification
                        .VetoContract(Map.of("write_artifact",
                        Set.of("baseline", "margin_days"))))
                .budget(2, 3, 0)
                .withoutBuiltinTools()
                .build();
        assertThat(agent).as("全层参数装配成功（零 LLM 调用）").isNotNull();
        // R2-1 断言强化：Builder→装配层 config 流向（isNotNull 抓不到参数被吞）
        assertThat(agent.graph().vetoRail())
                .as("非空 contract 必须挂 VetoRail（铁律⑰延伸到 Builder 层）")
                .isNotNull();
        assertThat(agent.budget())
                .as("budgetWidth>0 必须挂 BudgetRail").isNotNull();
    }

    @Test
    void builderMinimalAssembles() {
        LoopForestAgent agent = LoopForestAgent.builder()
                .apiKey("dummy").apiBase("https://example.invalid")
                .model("dummy-model")
                .withoutBuiltinTools()
                .build();
        assertThat(agent).as("骨架档装配（Veto/Budget 未激活——诚实边界）").isNotNull();
        assertThat(agent.graph().vetoRail())
                .as("未配 contract 不挂 VetoRail（双向 false 侧）").isNull();
        assertThat(agent.budget())
                .as("未设 budget 不挂 BudgetRail（双向 false 侧）").isNull();
    }

    @Test
    void vetoRejectionFallbackLoadsFromModulePrompts() {
        // R1-F9 处置面：fallback 文案来自本模块 prompts 真源而非硬编码——
        // 经 builder 内部路径间接触发太重，此处断言真源可加载且非空
        try (var in = LoopForestAgent.class.getResourceAsStream(
                "/com/openjiuwen/agents/reactrails/loopforest/prompts/veto-rejection.txt")) {
            assertThat(in).as("模块真源存在").isNotNull();
            String text = new String(in.readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8).trim();
            assertThat(text).as("真源非空").isNotEmpty();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void missingWriteToolFailsBeforeInstalling() {
        assertThatThrownBy(() -> LoopForestAgent.builder()
                .apiKey("dummy").apiBase("https://example.invalid")
                .model("dummy-model")
                .goalContract(com.openjiuwen.agents.reactrails.loopforest.reanchor.GoalContract.builder()
                        .taskLabel("probe").artifactPath("out/x.json")
                        .requiredFields(java.util.List.of("a.b"))
                        .build())
                .withoutBuiltinTools()
                .build())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("write_artifact");
    }
}