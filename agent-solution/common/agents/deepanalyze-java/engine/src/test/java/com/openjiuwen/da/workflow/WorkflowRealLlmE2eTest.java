/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.orchestration.BlueprintResult;
import com.openjiuwen.core.foundation.llm.modelclients.DefaultModelClientFactories;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.da.ProbeSampling;
import com.openjiuwen.da.config.DaProperties;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * deepanalyze 宿主侧真 LLM e2e——workflow_run 执行面与 delegate_task/task_output
 * 任务板经<b>生产成员工厂</b>（宿主 backend 口径）走真模型。
 *
 * <p>编排语义已由 orchestration 模块真机 e2e 覆盖；此处证 DA 装配接缝：
 * DaProperties → 成员 agent 构造 → runner/board 两执行面。断言结构化 +
 * 标记词（低温抄写口径）。</p>
 *
 * <p>Env：{@code OPENJIUWEN_API_KEY} + {@code OPENJIUWEN_BASE_URL}（缺任一跳过）；
 * {@code OPENJIUWEN_MODEL} 缺省 deepseek-v4-pro。</p>
 */
class WorkflowRealLlmE2eTest {
    private static final String KEY = System.getenv("OPENJIUWEN_API_KEY");
    private static final String BASE = System.getenv("OPENJIUWEN_BASE_URL");

    private static boolean envPresent() {
        return KEY != null && !KEY.isBlank() && BASE != null && !BASE.isBlank();
    }

    /**
     * 工具 invoke 返回值转 ToolOutput 信封（类型不符抛 AssertionError）。
     *
     * @param raw 工具 invoke 返回值
     * @return ToolOutput 信封（类型不符抛 AssertionError）
     */
    private static ToolOutput asToolOutput(final Object raw) {
        if (raw instanceof ToolOutput output) {
            return output;
        }
        throw new AssertionError("expected ToolOutput but was: " + raw.getClass());
    }

    private static DaProperties props() {
        DaProperties properties = new DaProperties();
        properties.getModel().getModel().put("model",
                System.getenv().getOrDefault("OPENJIUWEN_MODEL", "deepseek-v4-pro"));
        properties.getModel().getBackend().put("client_provider", "openai");
        properties.getModel().getBackend().put("api_key", KEY);
        properties.getModel().getBackend().put("base_url", BASE);
        return properties;
    }

    @Test
    void runnerDrivesRealPipelineWithHostBackend() {
        Assumptions.assumeTrue(envPresent(), "OPENJIUWEN_API_KEY/OPENJIUWEN_BASE_URL 未设置，跳过真 LLM e2e");
        DaWorkflowRunner runner = new DaWorkflowRunner(DaWorkflowRunner.defaultMemberFactory(props()), 2);

        BlueprintResult result = runner.run("""
                blueprint:
                  id: da-real-pipeline
                  type: pipeline
                  members:
                    - {id: finder, instruction: 只输出一行，内容恰好是 FIND-66，不要输出其它任何字符}
                    - {id: scribe, instruction: 把上游产物(upstream outputs 段)的内容原样抄写一遍，不要添加任何别的字}
                  steps:
                    - {id: s1, member: finder}
                    - {id: s2, member: scribe}
                """, "e2e-question").result();

        assertThat(result.stepOutcomes()).extracting(o -> o.stepId()).containsExactly("s1", "s2");
        assertThat(result.finalOutputText()).as("scribe 真产物").isPresent();
        assertThat(result.finalOutputText().orElseThrow()).as("handoff：FIND-66 流到下游").contains("FIND-66");
    }

    @Test
    void delegateAndPollRealTask() throws InterruptedException {
        Assumptions.assumeTrue(envPresent(), "OPENJIUWEN_API_KEY/OPENJIUWEN_BASE_URL 未设置，跳过真 LLM e2e");
        try (DaTaskBoard board = new DaTaskBoard(1)) {
            DelegateTaskTool delegate = new DelegateTaskTool(board,
                    DaWorkflowRunner.delegateExecutor(props()));
            TaskOutputTool output = new TaskOutputTool(board);

            ToolOutput submitted = asToolOutput(delegate.invoke(
                    Map.of("goal", "只输出一行，内容恰好是 DELEGATE-88，不要输出其它任何字符"), Map.of()));
            assertThat(((Map<?, ?>) submitted.getData()).get("status")).isEqualTo("submitted");

            ToolOutput status = null;
            long deadline = System.currentTimeMillis() + 120_000L;
            while (System.currentTimeMillis() < deadline) {
                status = asToolOutput(output.invoke(
                        Map.of("task_id", ((Map<?, ?>) submitted.getData()).get("task_id")), Map.of()));
                if (!"running".equals(((Map<?, ?>) status.getData()).get("status"))) {
                    break;
                }
                Thread.sleep(500);
            }
            assertThat(status).isNotNull();
            assertThat(((Map<?, ?>) status.getData()).get("status")).as("轮询到终态").isEqualTo("completed");
            assertThat(String.valueOf(((Map<?, ?>) status.getData()).get("output"))).contains("DELEGATE-88");
        }
    }

    @Test
    void hostAgentInvokesWorkflowRunInSession() {
        Assumptions.assumeTrue(envPresent(), "OPENJIUWEN_API_KEY/OPENJIUWEN_BASE_URL 未设置，跳过真 LLM e2e");
        java.util.concurrent.atomic.AtomicInteger membersBuilt = new java.util.concurrent.atomic.AtomicInteger();
        DaProperties properties = props();
        DaWorkflowRunner runner = new DaWorkflowRunner(member -> {
            membersBuilt.incrementAndGet();
            return DaWorkflowRunner.memberExecutor(properties, member.id());
        }, 2);
        WorkflowRunTool tool = new WorkflowRunTool(runner);

        DefaultModelClientFactories.ensureRegistered();
        var cliCfg = com.openjiuwen.core.foundation.llm.schema.ModelClientConfig.builder()
                .clientId("host-wf-e2e-" + System.nanoTime()).clientProvider("OpenAI")
                .apiKey(KEY).apiBase(BASE).verifySsl(false).build();
        var reqCfg = ProbeSampling.request(
                System.getenv().getOrDefault("OPENJIUWEN_MODEL", "deepseek-v4-pro"), 4000);
        ReActAgent host =
                new ReActAgent(
                        com.openjiuwen.core.singleagent.schema.AgentCard.builder().name("host-wf-e2e").build());
        host.setLlm(new com.openjiuwen.agents.reactrails.enforcing.ToolCallingEnforcingModel(cliCfg, reqCfg));
        host.getAbilityManager().add(tool.getCard());
        com.openjiuwen.core.runner.Runner.resourceMgr().removeTool(tool.getCard().getId(), null,
                com.openjiuwen.core.runner.base.TagMatchStrategy.ANY, true);
        com.openjiuwen.core.runner.Runner.resourceMgr().addTool(tool, host.getCard().getId());

        Object result = host.invoke("请调用 workflow_run 工具：template 填 research-pipeline，"
                + "question 填 \"用一句话说明可再生能源的重要性\"。调用完成后原样报告工具返回的 final_output。"
                + "不要跳过工具调用。", null);

        assertThat(result).as("宿主 agent 必须返回结果").isNotNull();
        assertThat(membersBuilt.get()).as("宿主真模型调用了 workflow_run 且蓝图真执行（成员被构建）")
                .isGreaterThanOrEqualTo(3);
    }
}
