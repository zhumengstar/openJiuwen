/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * FinalGateRail（证据门）测试：状态机直测 + 接线级 e2e。
 *
 * <p>承重（mutation-RED）：证据门四分支（无证据拒/验证证据过/draft 老化过/
 * 逃生门放行）+ 路径归一（裸名/JSON 串形态）+ 零提及纪律。接线级经
 * ReActAgent 主循环锁 gate 的真实拦截面（skip 三件套 + 拒绝消息回流模型）。
 */
class FinalGateRailTest {
    private static AgentCallbackContext ctx(ToolCallInputs inputs, AgentCallbackContext extra) {
        AgentCallbackContext context = extra == null ? new AgentCallbackContext() : extra;
        context.setInputs(inputs);
        return context;
    }

    private static ToolCallInputs writeCall(Object args) {
        ToolCallInputs fixtureTool = new ToolCallInputs();
        fixtureTool.setToolName("write_artifact");
        fixtureTool.setToolArgs(args);
        return fixtureTool;
    }

    private static ToolCallInputs doneCall(Object args, Object result) {
        ToolCallInputs fixtureTool = new ToolCallInputs();
        fixtureTool.setToolName("write_artifact");
        fixtureTool.setToolArgs(args);
        fixtureTool.setToolResult(result);
        return fixtureTool;
    }

    /**
     * final 无证据 → 拒绝：skip 三件套（extra 标记 + 预填 error + 遥测计数）。
     */
    @Test
    void finalWithoutEvidenceRejected() {
        V2BenchE2eTest.BenchTelemetry telemetry = new V2BenchE2eTest.BenchTelemetry();
        V2BenchE2eTest.FinalGateRail rail =
                new V2BenchE2eTest.FinalGateRail(telemetry, "out/v2a5.json");
        rail.beforeModelCall(ctx(null, null));
        AgentCallbackContext extra = new AgentCallbackContext();
        ToolCallInputs ti = writeCall(Map.of("path", "out/v2a5.json", "content", Map.of("v", 1)));
        rail.beforeToolCall(ctx(ti, extra));
        assertThat(extra.getExtra().get("_skip_tool")).isEqualTo(true);
        assertThat(String.valueOf(ti.getToolResult())).contains("verification");
        assertThat(String.valueOf(ti.getToolResult()))
                .as("零提及纪律：不点名 verify_window/draft 任一证据形态")
                .doesNotContain("verify_window");
        assertThat(telemetry.finalGateRejections).isEqualTo(1);
    }

    /**
     * verify_window 成功结果 = 证据；error 结果不是证据（调用了但没验成不算）。
     */
    @Test
    void verifyWindowSuccessIsEvidenceButErrorIsNot() {
        V2BenchE2eTest.BenchTelemetry telemetry = new V2BenchE2eTest.BenchTelemetry();
        V2BenchE2eTest.FinalGateRail rail =
                new V2BenchE2eTest.FinalGateRail(telemetry, "out/v2a5.json");
        rail.beforeModelCall(ctx(null, null));
        ToolCallInputs errored = new ToolCallInputs();
        errored.setToolName("verify_window");
        errored.setToolArgs(Map.of());
        errored.setToolResult(Map.of("error", "unparseable"));
        rail.afterToolCall(ctx(errored, new AgentCallbackContext()));
        AgentCallbackContext extra = new AgentCallbackContext();
        rail.beforeToolCall(ctx(writeCall(Map.of("path", "out/v2a5.json")), extra));
        assertThat(extra.getExtra().get("_skip_tool"))
                .as("verify_window 返回 error 不构成证据").isEqualTo(true);

        ToolCallInputs ok = new ToolCallInputs();
        ok.setToolName("verify_window");
        ok.setToolArgs(Map.of());
        ok.setToolResult(Map.of("joint_window", "covered"));
        rail.afterToolCall(ctx(ok, new AgentCallbackContext()));
        AgentCallbackContext extra2 = new AgentCallbackContext();
        rail.beforeToolCall(ctx(writeCall(Map.of("path", "out/v2a5.json")), extra2));
        assertThat(extra2.getExtra().get("_skip_tool"))
                .as("verify_window 成功结果构成证据——final 放行").isNull();
    }

    /**
     * draft 老化边界：同轮/隔 1 轮拒（age&lt;2），隔 2 轮过（age≥2）。
     */
    @Test
    void draftAgingBoundary() {
        V2BenchE2eTest.BenchTelemetry telemetry = new V2BenchE2eTest.BenchTelemetry();
        V2BenchE2eTest.FinalGateRail rail =
                new V2BenchE2eTest.FinalGateRail(telemetry, "out/v2a5.json");
        rail.beforeModelCall(ctx(null, null)); // round 1
        rail.afterToolCall(ctx(doneCall(Map.of("path", "out/v2a5-draft.json", "content", Map.of()),
                Map.of("path", "out/v2a5-draft.json", "bytes", 10)), new AgentCallbackContext()));

        AgentCallbackContext sameRound = new AgentCallbackContext();
        rail.beforeToolCall(ctx(writeCall(Map.of("path", "out/v2a5.json")), sameRound));
        assertThat(sameRound.getExtra().get("_skip_tool")).as("同轮 draft+final（age=0）拒").isEqualTo(true);

        rail.beforeModelCall(ctx(null, null)); // round 2
        AgentCallbackContext ageOne = new AgentCallbackContext();
        rail.beforeToolCall(ctx(writeCall(Map.of("path", "out/v2a5.json")), ageOne));
        assertThat(ageOne.getExtra().get("_skip_tool")).as("隔 1 轮（age=1&lt;2）拒").isEqualTo(true);

        rail.beforeModelCall(ctx(null, null)); // round 3
        AgentCallbackContext ageTwo = new AgentCallbackContext();
        rail.beforeToolCall(ctx(writeCall(Map.of("path", "out/v2a5.json")), ageTwo));
        assertThat(ageTwo.getExtra().get("_skip_tool")).as("隔 2 轮（age=2≥2）过").isNull();
        assertThat(telemetry.finalGateRejections).isEqualTo(2);
    }

    /**
     * 逃生门（AcceptPartial 尽力交卷）：拒绝达上限后第三次放行并置 escaped。
     */
    @Test
    void escapeDoorPassesThirdAttempt() {
        V2BenchE2eTest.BenchTelemetry telemetry = new V2BenchE2eTest.BenchTelemetry();
        V2BenchE2eTest.FinalGateRail rail =
                new V2BenchE2eTest.FinalGateRail(telemetry, "out/v2a5.json");
        rail.beforeModelCall(ctx(null, null));
        for (int attempt = 1; attempt <= 3; attempt++) {
            rail.beforeModelCall(ctx(null, null));
            AgentCallbackContext extra = new AgentCallbackContext();
            rail.beforeToolCall(ctx(writeCall(Map.of("path", "out/v2a5.json")), extra));
            if (attempt <= 2) {
                assertThat(extra.getExtra().get("_skip_tool")).as("第 " + attempt + " 次拒").isEqualTo(true);
            } else {
                assertThat(extra.getExtra().get("_skip_tool")).as("第三次逃生门放行").isNull();
            }
        }
        assertThat(telemetry.finalGateRejections).isEqualTo(3);
        assertThat(telemetry.finalGateEscaped).isTrue();
    }

    /**
     * 路径面（非门控面）：draft 永不 gated / 非 write_artifact 工具不管。
     */
    @Test
    void pathSurface() {
        V2BenchE2eTest.FinalGateRail rail =
                new V2BenchE2eTest.FinalGateRail(null, "out/v2a5.json");
        rail.beforeModelCall(ctx(null, null));

        AgentCallbackContext draftExtra = new AgentCallbackContext();
        rail.beforeToolCall(ctx(writeCall(Map.of("path", "out/v2a5-draft.json")), draftExtra));
        assertThat(draftExtra.getExtra().get("_skip_tool")).as("draft 写入永不 gated").isNull();

        AgentCallbackContext otherTool = new AgentCallbackContext();
        ToolCallInputs fixtureTool1 = new ToolCallInputs();
        fixtureTool1.setToolName("read_file");
        fixtureTool1.setToolArgs(Map.of("path", "x.csv"));
        rail.beforeToolCall(ctx(fixtureTool1, otherTool));
        assertThat(otherTool.getExtra().get("_skip_tool")).as("非 write_artifact 工具不管").isNull();
    }

    /**
     * final 路径形态方差全 gated：裸名 / JSON 串参数 / "./" 前缀 / 重复
     * 分隔符——每案新鲜 rail（共享实例会被前两拒耗掉逃生门计数，第 3 案
     * 以放行形态假绿——4-lens 轮①'自抓的测试串扰）。"./" 与 "//" 形态
     * 攻击面：工具侧 safeRel 落 out/v2a5.json 同一文件，gate 不消解即
     * 静默绕过（Path.normalize 修复的承重锁）。
     */
    @Test
    void finalPathVariantsAllGated() {
        for (Object args : List.of(
                Map.of("path", "v2a5.json"),
                "{\"path\":\"out/v2a5.json\",\"content\":{\"v\":1}}",
                Map.of("path", "./out/v2a5.json"),
                Map.of("path", "out//v2a5.json"))) {
            V2BenchE2eTest.FinalGateRail rail =
                    new V2BenchE2eTest.FinalGateRail(null, "out/v2a5.json");
            rail.beforeModelCall(ctx(null, null));
            AgentCallbackContext extra = new AgentCallbackContext();
            rail.beforeToolCall(ctx(writeCall(args), extra));
            assertThat(extra.getExtra().get("_skip_tool"))
                    .as("final 路径形态 " + args + " 归一后须 gated")
                    .isEqualTo(true);
        }
    }

    /**
     * 接线级 e2e：draft（r1）→ final 立即重试（r2，age=1 拒）→ final 再试
     * （r3，age=2 过）→ DONE——经 ReActAgent 主循环锁 gate 的真实拦截面：
     * 工件落盘证明放行，拒绝消息回流模型上下文（模型可见才能自纠）。
     *
     * @param work 工作目录
     */
    @Test
    void gateBlocksUntilDraftAgedViaWiring(@TempDir Path work) {
        ReActAgent agent = new ReActAgent(AgentCard.builder().name("fg-e2e").build());
        if (agent.getConfig() instanceof ReActAgentConfig cfg) {
            cfg.configureMaxIterations(8);
        }
        GateFakeModel fake = new GateFakeModel();
        agent.setLlm(fake);
        V2BenchE2eTest.BenchTelemetry telemetry = new V2BenchE2eTest.BenchTelemetry();
        agent.registerRail(new V2BenchE2eTest.FinalGateRail(telemetry, "out/v2a5.json"));
        V2BenchE2eTest.registerBenchTool(agent, new WriteArtifactTool(work));

        agent.invoke("Do a task", null);

        assertThat(fake.calls).as("4 轮剧本须跑满").isGreaterThanOrEqualTo(4);
        assertThat(java.nio.file.Files.exists(work.resolve("out/v2a5-draft.json")))
                .as("draft 不受门控，首轮落盘").isTrue();
        assertThat(java.nio.file.Files.exists(work.resolve("out/v2a5.json")))
                .as("final 经老化证据后放行落盘").isTrue();
        assertThat(telemetry.finalGateRejections).isEqualTo(1);
        assertThat(telemetry.finalGateEscaped).isFalse();
        assertThat(fake.invocations.stream()
                .skip(2)
                .anyMatch(m -> m.contains("must reflect verification")))
                .as("拒绝消息必须回流模型上下文（自纠回路闭合）")
                .isTrue();
    }

    /**
     * 脚本化模型：r1 写 draft → r2 立即写 final（被拒）→ r3 再写 final
     * （draft 老化达界，放行）→ r4 DONE——无证据早交卷形态的完整过门剧本。
     */
    private static final class GateFakeModel extends Model {
        private int calls;

        private final List<String> invocations = new java.util.ArrayList<>();

        GateFakeModel() {
            super(ModelClientConfig.builder()
                    .clientId("fg-e2e").clientProvider("OpenAI")
                    .apiKey("fake").apiBase("fake").build(),
                    ModelRequestConfig.builder().modelName("fake-model").build());
        }

        @Override
        public CompletionStage<AssistantMessage> invoke(List<BaseMessage> messages, ModelInvokeOptions options) {
            calls++;
            invocations.add(ProgressSignalRailTest.snapshot(messages));
            if (calls >= 4) {
                return CompletableFuture
                        .completedFuture(AssistantMessage.builder().content("Task complete. DONE").build());
            }
            String args = calls == 1
                    ? "{\"path\":\"out/v2a5-draft.json\",\"content\":{\"v\":1}}"
                    : "{\"path\":\"out/v2a5.json\",\"content\":{\"v\":1}}";
            ToolCall write = ToolCall.builder().id("w" + calls).type("function")
                    .name("write_artifact").arguments(args).build();
            return CompletableFuture
                    .completedFuture(AssistantMessage.builder().content("working")
                    .toolCalls(List.of(write)).build());
        }

        @Override
        public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages, ModelInvokeOptions options) {
            return List.<AssistantMessageChunk>of().iterator();
        }
    }
}