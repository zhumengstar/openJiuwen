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
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * ProgressSignalRail（P7' 状态镜）测试：状态机直测 + 接线级 e2e。
 *
 * <p>承重（mutation-RED）：状态机的"无进展累计-新信息重置-触发武装-进展
 * 解除武装"四态转换；e2e 经 ReActAgent 主循环锁 rail 的真实接线
 * （staleness-smoke qp run2 实证：16 次同款重复写在无状态镜下纯耗预算）。
 */
class ProgressSignalRailTest {
    /**
     * 状态机四态：连续无进展达阈值触发一次；新信息重置；武装后进展才解除；
     * 重复同款 write（同指纹）不计进展。
     */
    @Test
    void trackerStateTransitions() {
        V2BenchE2eTest.ProgressTracker t = new V2BenchE2eTest.ProgressTracker();
        // 首读+首写=进展轮
        assertThat(t.noteRead("a.csv")).isTrue();
        assertThat(t.noteWrite("out/v2a5.json", "fp1")).isTrue();
        assertThat(t.roundEnd()).isFalse();
        // 连续 4 轮无进展（重复同款写，同指纹）
        for (int i = 0; i < 3; i++) {
            assertThat(t.noteWrite("out/v2a5.json", "fp1")).isFalse();
            assertThat(t.roundEnd()).isFalse();
        }
        assertThat(t.noteWrite("out/v2a5.json", "fp1")).isFalse();
        assertThat(t.roundEnd())
                .as("第 4 个无进展轮应武装信号（触发一次）")
                .isTrue();
        // 武装后：继续无进展不再触发
        assertThat(t.roundEnd()).isFalse();
        // 重复读已见文件不计进展
        assertThat(t.noteRead("a.csv")).isFalse();
        assertThat(t.roundEnd()).isFalse();
        // 新文件=进展 → 解除武装并重置计数
        assertThat(t.noteRead("b.csv")).isTrue();
        assertThat(t.roundEnd()).isFalse();
        // 再度连续无进展 4 轮 → 可再次触发
        for (int i = 0; i < 3; i++) {
            assertThat(t.roundEnd()).isFalse();
        }
        assertThat(t.roundEnd())
                .as("进展解除武装后再次达到阈值应可触发")
                .isTrue();
        // grep 观察流：新 pattern 计进展；同款重复 grep 不计（R1 修复的锁定）
        assertThat(t.noteObserve("rate|daily|36")).isTrue();
        assertThat(t.roundEnd()).isFalse();
        assertThat(t.noteObserve("rate|daily|36")).isFalse();
    }

    /**
     * 接线级 e2e：FakeModel 序列（读+写→4 个纯文本无工具轮）→ 断言状态镜
     * 注入出现在无进展轮之后的模型请求里（mutation-RED：删 rail 的
     * pushSteering 调用则本测试红）。
     *
     * @param work 工作目录
     */
    @Test
    void progressSignalReachesModelViaWiring(@TempDir Path work) {
        ReActAgent agent = new ReActAgent(AgentCard.builder().name("progress-e2e").build());
        if (agent.getConfig() instanceof ReActAgentConfig cfg) {
            cfg.configureMaxIterations(10);
        }
        LoopingFakeModel fake = new LoopingFakeModel();
        agent.setLlm(fake);
        V2BenchE2eTest.BenchTelemetry telemetry = new V2BenchE2eTest.BenchTelemetry();
        agent.registerRail(new V2BenchE2eTest.ProgressSignalRail(telemetry, "out/v2a5.json"));
        V2BenchE2eTest.registerBenchTool(agent, new WriteArtifactTool(work));
        com.openjiuwen.core.runner.Runner.resourceMgr().removeTool("read_file", null,
                com.openjiuwen.core.runner.base.TagMatchStrategy.ANY, true);
        com.openjiuwen.core.runner.Runner.resourceMgr().addTool(
                new ReadFileTool(work), agent.getCard().getId());

        agent.invoke("Do a task", null);

        assertThat(fake.calls).isGreaterThanOrEqualTo(5);
        boolean anyRoundHasSignal = fake.invocations.stream()
                .skip(1)
                .anyMatch(m -> m.contains("Progress signal:"));
        assertThat(anyRoundHasSignal)
                .as("无进展 4 轮后，后续模型请求须含状态镜注入")
                .isTrue();
        assertThat(telemetry.steeringCount("progress"))
                .as("注入必须经 benchPush 计数（行为-遥测同步律构造层）")
                .isGreaterThanOrEqualTo(1);
    }

    /**
     * 接线级分派锁（4-lens 轮②）：八轮 else-if 链→并列 if 重写后，
     * read/grep 两支经真实主循环逐支触发——read 读到真文件（新文件计
     * 进展）、grep 新观察指纹各自重置无进展计数。反证锁：双复位场景下
     * 无进展轮最多连 2 个，断零信号；任一支断路则 np 序列累计达 4 必
     * 触发信号（read 断→轮⑤⑥ 触发；grep 断→轮⑧⑨ 触发）——断言即红。
     * read 支为新增覆盖：旧接线测试 round-1 读的是尚未写入的文件，
     * ReadFileTool 返回 error Map（无 path/text），该支从未真正触发。
     *
     * @param work 工作目录
     */
    @Test
    void observeDispatchResetsProgressCounterViaWiring(@TempDir Path work) {
        ReActAgent agent = new ReActAgent(AgentCard.builder().name("observe-e2e").build());
        if (agent.getConfig() instanceof ReActAgentConfig cfg) {
            cfg.configureMaxIterations(12);
        }
        ObserveFakeModel fake = new ObserveFakeModel();
        agent.setLlm(fake);
        V2BenchE2eTest.BenchTelemetry telemetry = new V2BenchE2eTest.BenchTelemetry();
        agent.registerRail(new V2BenchE2eTest.ProgressSignalRail(telemetry, "out/v2a5.json"));
        V2BenchE2eTest.registerBenchTool(agent, new WriteArtifactTool(work));
        V2BenchE2eTest.registerBenchTool(agent, new ReadFileTool(work));
        V2BenchE2eTest.registerBenchTool(agent, new GrepTool(work));

        agent.invoke("Do a task", null);

        assertThat(fake.calls).as("10 轮剧本须跑满（少于则零信号断言空转）")
                .isGreaterThanOrEqualTo(10);
        assertThat(fake.invocations.stream().noneMatch(m -> m.contains("Progress signal:")))
                .as("read/grep 双复位后无进展轮至多连 2——零信号；信号出现即分派支断路")
                .isTrue();
        assertThat(telemetry.steeringCount("progress"))
                .as("零注入=零 benchPush 计数（行为-遥测同步律）")
                .isZero();
    }

    /**
     * 脚本化模型（分派锁剧本）：write 基线 → 2 无进展 → read 复位 →
     * 2 无进展 → grep 复位 → 2 无进展 → DONE——任何复位失效都会让
     * 无进展累计达阈值（4）触发状态镜注入。
     */
    private static final class ObserveFakeModel extends Model {
        private int calls;

        private final List<String> invocations = new java.util.ArrayList<>();

        ObserveFakeModel() {
            super(ModelClientConfig.builder()
                    .clientId("observe-e2e").clientProvider("OpenAI")
                    .apiKey("fake").apiBase("fake").build(),
                    ModelRequestConfig.builder().modelName("fake-model").build());
        }

        @Override
        public CompletionStage<AssistantMessage> invoke(List<BaseMessage> messages, ModelInvokeOptions options) {
            calls++;
            invocations.add(ProgressSignalRailTest.snapshot(messages));
            String dupWrite = "{\"path\":\"out/v2a5.json\",\"content\":{\"v\":1}}";
            ToolCall tool = switch (calls) {
                case 1 -> ToolCall.builder().id("w1").type("function")
                        .name("write_artifact").arguments(dupWrite).build();
                case 4 -> ToolCall.builder().id("r1").type("function")
                        .name("read_file").arguments("{\"path\":\"out/v2a5.json\"}").build();
                case 7 -> ToolCall.builder().id("g1").type("function")
                        .name("grep").arguments("{\"pattern\":\"v\"}").build();
                default -> ToolCall.builder().id("w" + calls).type("function")
                        .name("write_artifact").arguments(dupWrite).build();
            };
            if (calls == 10) {
                return CompletableFuture
                        .completedFuture(AssistantMessage.builder().content("Task complete. DONE").build());
            }
            return CompletableFuture
                    .completedFuture(AssistantMessage.builder().content("working")
                    .toolCalls(List.of(tool)).build());
        }

        @Override
        public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages, ModelInvokeOptions options) {
            return List.<AssistantMessageChunk>of().iterator();
        }
    }

    /**
     * 脚本化模型：第 1 轮 read+write（建立进展基线），之后纯文本轮
     * （bare——被 ContinuationRail 之外的主循环 answer 退出？——不，本测试
     * 不挂续跑：纯文本轮会终止。改为：每轮重复同款 write（无新信息）——
     * 复刻 qp run2 的重复写形态）。
     */
    private static final class LoopingFakeModel extends Model {
        private int calls;

        private final List<String> invocations = new java.util.ArrayList<>();

        LoopingFakeModel() {
            super(ModelClientConfig.builder()
                    .clientId("progress-e2e").clientProvider("OpenAI")
                    .apiKey("fake").apiBase("fake").build(),
                    ModelRequestConfig.builder().modelName("fake-model").build());
        }

        @Override
        public CompletionStage<AssistantMessage> invoke(List<BaseMessage> messages, ModelInvokeOptions options) {
            calls++;
            invocations.add(snapshot(messages));
            if (calls == 1) {
                ToolCall read = ToolCall.builder().id("r1").type("function")
                        .name("read_file").arguments("{\"path\":\"out/v2a5.json\"}")
                        .build();
                return CompletableFuture.completedFuture(
                        AssistantMessage.builder().content("reading")
                        .toolCalls(List.of(read)).build());
            }
            if (calls == 2) {
                ToolCall write = ToolCall.builder().id("w1").type("function")
                        .name("write_artifact")
                        .arguments("{\"path\":\"out/v2a5.json\",\"content\":{\"v\":1}}")
                        .build();
                return CompletableFuture.completedFuture(
                        AssistantMessage.builder().content("writing")
                        .toolCalls(List.of(write)).build());
            }
            if (calls <= 9) {
                ToolCall dup = ToolCall.builder().id("w" + calls).type("function")
                        .name("write_artifact")
                        .arguments("{\"path\":\"out/v2a5.json\",\"content\":{\"v\":1}}")
                        .build();
                return CompletableFuture.completedFuture(
                        AssistantMessage.builder().content("rewrite again")
                        .toolCalls(List.of(dup)).build());
            }
            return CompletableFuture.completedFuture(AssistantMessage.builder().content("Task complete. DONE").build());
        }

        @Override
        public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages, ModelInvokeOptions options) {
            return List.<AssistantMessageChunk>of().iterator();
        }
    }

    static String snapshot(Object messages) {
        StringBuilder sb = new StringBuilder();
        if (messages instanceof Iterable<?> it) {
            for (Object m : it) {
                sb.append(String.valueOf(m));
                if (m instanceof com.openjiuwen.core.foundation.llm.schema.BaseMessage bm) {
                    sb.append(' ').append(String.valueOf(bm.getContent()));
                }
                sb.append('\n');
            }
        }
        return sb.toString();
    }
}