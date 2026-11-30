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
 * qp 形态精确复现（P7 信号零注入的装置 bug 狩猎）：多工具轮（每轮 3 个
 * read_file 混合首读/重复读）+ 一次 draft 写入 + 后续每轮重复读已见文件
 * （P5 拦截形态）——真实 p7/p7.1 冒烟的 qp 四发信号全灭的实验室复现。
 */
class QpShapeReproTest {
    private static final class QpFake extends Model {
        private int calls;
        private final List<String> invocations = new java.util.ArrayList<>();

        QpFake() {
            super(ModelClientConfig.builder().clientId("qp-repro")
                    .clientProvider("OpenAI").apiKey("fake").apiBase("fake").build(),
                    ModelRequestConfig.builder().modelName("fake").build());
        }

        private ToolCall read(String p) {
            return ToolCall.builder().id("r" + calls + p).type("function")
                    .name("read_file").arguments("{\"path\":\"" + p + "\"}").build();
        }

        @Override
        public CompletionStage<AssistantMessage> invoke(List<BaseMessage> messages, ModelInvokeOptions options) {
            calls++;
            invocations.add(String.valueOf(messages));
            if (calls == 1) {
                return CompletableFuture.completedFuture(AssistantMessage.builder().content("explore")
                        .toolCalls(List.of(read("corpus/a.md"), read("corpus/b.md"))).build());
            }
            if (calls == 2) {
                return CompletableFuture.completedFuture(AssistantMessage.builder().content("explore more")
                        .toolCalls(List.of(read("corpus/c.md"), read("corpus/a.md"))).build());
            }
            if (calls == 3) {
                ToolCall w = ToolCall.builder().id("w1").type("function")
                        .name("write_artifact")
                        .arguments("{\"path\":\"out/v2a5-draft.json\",\"content\":{\"v\":1}}")
                        .build();
                return CompletableFuture
                        .completedFuture(AssistantMessage.builder().content("draft")
                        .toolCalls(List.of(w)).build());
            }
            // r4+：qp 复读形态——每轮重复读已见文件（触发 P5 拦截）
            if (calls <= 12) {
                return CompletableFuture.completedFuture(AssistantMessage.builder().content("analyze again")
                        .toolCalls(List.of(read("corpus/a.md"), read("corpus/b.md"),
                                read("corpus/c.md"))).build());
            }
            return CompletableFuture.completedFuture(AssistantMessage.builder().content("Task complete. DONE").build());
        }

        @Override
        public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages, ModelInvokeOptions options) {
            return List.<AssistantMessageChunk>of().iterator();
        }
    }

    @Test
    void qpShapeShouldStillTriggerProgressSignal(@TempDir Path work) throws Exception {
        java.nio.file.Files.writeString(work.resolve("corpus_a.md"), "# t\nd1,d2\n");
        ReActAgent agent = new ReActAgent(AgentCard.builder().name("qp-repro").build());
        if (agent.getConfig() instanceof ReActAgentConfig cfg) {
            cfg.configureMaxIterations(14);
        }
        QpFake fake = new QpFake();
        agent.setLlm(fake);
        V2BenchE2eTest.BenchTelemetry telemetry = new V2BenchE2eTest.BenchTelemetry();
        agent.registerRail(new V2BenchE2eTest.ProgressSignalRail(telemetry, "out/v2a5.json"));
        V2BenchE2eTest.registerBenchTool(agent, new WriteArtifactTool(work));
        var rm = com.openjiuwen.core.runner.Runner.resourceMgr();
        rm.removeTool("read_file", null,
                com.openjiuwen.core.runner.base.TagMatchStrategy.ANY, true);
        rm.addTool(new ReadFileTool(work), agent.getCard().getId());

        agent.invoke("task", null);

        assertThat(telemetry.steeringCount("progress"))
                .as("qp 形态（多工具轮+P5 拦截复读）也必须触发状态镜——真实冒烟四发全灭")
                .isGreaterThanOrEqualTo(1);
    }
}