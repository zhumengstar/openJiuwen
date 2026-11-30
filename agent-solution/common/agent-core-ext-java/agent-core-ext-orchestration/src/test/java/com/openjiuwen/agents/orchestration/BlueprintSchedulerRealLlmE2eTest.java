/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.reactrails.enforcing.ToolCallingEnforcingModel;
import com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest;
import com.openjiuwen.core.foundation.llm.modelclients.DefaultModelClientFactories;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 蓝图调度器真 LLM e2e——验证「成员绑定接缝」：真实 agent（真模型）经
 * {@link ReActAgentMember} 绑定后被调度器照图驱动。
 *
 * <p>确定性内核（顺序/传递/登记序/跳过）已由 {@link BlueprintSchedulerTest}
 * 用 stub 覆盖；本 e2e 只证接缝——真 agent 能绑、能被驱动、产物真实流动。
 * 断言刻意结构化（顺序/非空/分支数），不锁内容（真 LLM 输出不可逐字断言）；
 * 唯一内容断言是 handoff 标记（低温 + 明确指令，符合 react-rails 真 LLM e2e
 * 先例的稳健度口径）。</p>
 *
 * <p>Env：{@code OPENJIUWEN_API_KEY} + {@code OPENJIUWEN_BASE_URL}（缺任一跳过）；
 * {@code OPENJIUWEN_MODEL} 缺省 deepseek-v4-pro。启动纪律：真 LLM 实验由用户启动。</p>
 */
class BlueprintSchedulerRealLlmE2eTest {
    private static final String KEY = System.getenv("OPENJIUWEN_API_KEY");
    private static final String BASE = System.getenv("OPENJIUWEN_BASE_URL");

    private static boolean envPresent() {
        return KEY != null && !KEY.isBlank() && BASE != null && !BASE.isBlank();
    }

    private static ReActAgent memberAgent(final String name) {
        DefaultModelClientFactories.ensureRegistered();
        ModelClientConfig cliCfg = ModelClientConfig.builder()
                .clientId("orch-e2e-" + name + "-" + System.nanoTime()).clientProvider("OpenAI")
                .apiKey(KEY).apiBase(BASE).verifySsl(false).build();
        String model = System.getenv().getOrDefault("OPENJIUWEN_MODEL", "deepseek-v4-pro");
        ModelRequestConfig reqCfg = ModelRequestConfig.builder()
                .modelName(model).temperature(0.0).maxTokens(4000).build();
        ReActAgent agent = new ReActAgent(AgentCard.builder().name("orch-e2e-" + name).build());
        agent.setLlm(new ToolCallingEnforcingModel(cliCfg, reqCfg));
        return agent;
    }

    @Test
    void pipelineDrivesRealAgentsAndHandsOffRealOutput() {
        Assumptions.assumeTrue(envPresent(), "OPENJIUWEN_API_KEY/OPENJIUWEN_BASE_URL 未设置，跳过真 LLM e2e");
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: real-pipeline-e2e
                  type: pipeline
                  members:
                    - {id: searcher, instruction: 输出一行，内容恰好是 SOLAR-77，不要输出其它任何字符}
                    - {id: writer, instruction: 把上游产物(upstream outputs 段)的内容原样抄写一遍，不要添加任何别的字}
                  steps:
                    - {id: s1, member: searcher}
                    - {id: s2, member: writer}
                """);
        Map<String, com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor> bindings =
                new LinkedHashMap<>();
        bindings.put("searcher", new ReActAgentMember(memberAgent("searcher")));
        bindings.put("writer", new ReActAgentMember(memberAgent("writer")));
        TraceForest forest = new TraceForest();

        BlueprintResult result;
        try (BlueprintScheduler scheduler = new BlueprintScheduler(forest, 1)) {
            result = scheduler.execute(spec, bindings, "e2e-user-input");
        }

        List<String> order = result.stepOutcomes().stream().map(StepOutcome::stepId).toList();
        assertThat(order).containsExactly("s1", "s2");
        assertThat(result.outcomes().get("s1").outputText()).as("searcher 真产物").isPresent();
        assertThat(result.finalOutputText()).as("writer 真产物").isPresent();
        assertThat(result.finalOutputText().orElseThrow()).as("handoff：上游真内容流到下游（低温抄写）")
                .contains("SOLAR-77");
        assertThat(forest.size()).as("根 + 两步 = 3 分支").isEqualTo(3);
    }

    @Test
    void parallelDrivesRealAgentsInDeclarationOrder() {
        Assumptions.assumeTrue(envPresent(), "OPENJIUWEN_API_KEY/OPENJIUWEN_BASE_URL 未设置，跳过真 LLM e2e");
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: real-parallel-e2e
                  type: parallel
                  members:
                    - {id: east, instruction: 只输出一个字：东}
                    - {id: west, instruction: 只输出一个字：西}
                """);
        Map<String, com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor> bindings =
                new LinkedHashMap<>();
        bindings.put("east", new ReActAgentMember(memberAgent("east")));
        bindings.put("west", new ReActAgentMember(memberAgent("west")));
        TraceForest forest = new TraceForest();

        BlueprintResult result;
        try (BlueprintScheduler scheduler = new BlueprintScheduler(forest, 2)) {
            result = scheduler.execute(spec, bindings, "e2e-user-input");
        }

        assertThat(result.stepOutcomes()).extracting(StepOutcome::memberId).containsExactly("east", "west");
        assertThat(result.outcomes().get("east").outputText()).isPresent();
        assertThat(result.outcomes().get("west").outputText()).isPresent();
        assertThat(forest.size()).isEqualTo(3);
    }

    @Test
    void crossValidationAuditorAggregatesAllPerspectives() {
        Assumptions.assumeTrue(envPresent(), "OPENJIUWEN_API_KEY/OPENJIUWEN_BASE_URL 未设置，跳过真 LLM e2e");
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: real-cv-e2e
                  type: cross_validation
                  perspectives:
                    - {id: lensA, instruction: 只输出一行，内容恰好是 LENS-A-41，不要输出其它任何字符}
                    - {id: lensB, instruction: 只输出一行，内容恰好是 LENS-B-53，不要输出其它任何字符}
                  auditor:
                    id: final-judge
                    instruction: 你的回答必须先原样列出上游产物中的全部标记词（如 LENS-A-41），再给一句话综合
                """);
        Map<String, com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor> bindings =
                new LinkedHashMap<>();
        bindings.put("lensA", new ReActAgentMember(memberAgent("lensA")));
        bindings.put("lensB", new ReActAgentMember(memberAgent("lensB")));
        bindings.put("final-judge", new ReActAgentMember(memberAgent("final-judge")));
        TraceForest forest = new TraceForest();

        BlueprintResult result;
        try (BlueprintScheduler scheduler = new BlueprintScheduler(forest, 2)) {
            result = scheduler.execute(spec, bindings, "e2e-user-input");
        }

        assertThat(result.stepOutcomes()).extracting(StepOutcome::stepId)
                .containsExactlyInAnyOrder("p_lensA", "p_lensB", "audit");
        assertThat(result.outcomes().get("p_lensA").outputText()).as("视角A真产物").isPresent();
        assertThat(result.finalOutputText()).as("审计员真产物").isPresent();
        assertThat(result.finalOutputText().orElseThrow()).as("审计聚合：双视角真内容都到审计员")
                .contains("LENS-A-41").contains("LENS-B-53");
        assertThat(forest.size()).as("根 + 双视角 + 审计 = 4 分支").isEqualTo(4);
    }

    @Test
    void crossValidationWithReviewRoundRunsRealCritiques() {
        Assumptions.assumeTrue(envPresent(), "OPENJIUWEN_API_KEY/OPENJIUWEN_BASE_URL 未设置，跳过真 LLM e2e");
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: real-cv-review-e2e
                  type: cross_validation
                  review: true
                  perspectives:
                    - {id: pro, instruction: 只输出一行，内容恰好是 PRO-21，不要输出其它任何字符}
                    - {id: con, instruction: 只输出一行，内容恰好是 CON-35，不要输出其它任何字符}
                  auditor:
                    id: judge
                    instruction: 你的回答必须先原样列出上游产物中的全部标记词，再给一句话综合
                """);
        Map<String, com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor> bindings =
                new LinkedHashMap<>();
        bindings.put("pro", new ReActAgentMember(memberAgent("pro")));
        bindings.put("con", new ReActAgentMember(memberAgent("con")));
        bindings.put("review_pro", new ReActAgentMember(memberAgent("review-pro")));
        bindings.put("review_con", new ReActAgentMember(memberAgent("review-con")));
        bindings.put("judge", new ReActAgentMember(memberAgent("judge")));
        TraceForest forest = new TraceForest();

        BlueprintResult result;
        try (BlueprintScheduler scheduler = new BlueprintScheduler(forest, 2)) {
            result = scheduler.execute(spec, bindings, "e2e-user-input");
        }

        assertThat(result.stepOutcomes()).extracting(StepOutcome::stepId)
                .containsExactlyInAnyOrder("p_pro", "p_con", "r_pro", "r_con", "audit");
        assertThat(result.outcomes().get("r_pro").outputText()).as("互审轮真产物").isPresent();
        assertThat(result.finalOutputText()).as("审计员真产物").isPresent();
        assertThat(result.finalOutputText().orElseThrow()).as("审计聚合含双视角标记").contains("PRO-21")
                .contains("CON-35");
        assertThat(forest.size()).as("根 + 双视角 + 双互审 + 审计 = 6 分支").isEqualTo(6);
    }
}
