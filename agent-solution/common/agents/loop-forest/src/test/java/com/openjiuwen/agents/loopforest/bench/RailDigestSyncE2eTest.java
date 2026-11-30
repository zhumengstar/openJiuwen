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
 * staleness 修复（bug④）的接线级 e2e：FakeModel 发 write_artifact 工具
 * 调用，BenchContextRail 的 afterToolCall 须同步 digest 钉块——下一轮
 * 模型请求里 [File digests] 呈现写入后的新内容而非冻结旧版。
 *
 * <p>与纯函数测试的区别：本测试经 ReActAgent 主循环-工具执行-rail 回调的
 * 完整接线（mutation-RED：删 rail 的 syncDigestOnWrite 调用则红）。
 * P1P5 冒烟 run2 实证：钉块冻结 v1、18 次写入不刷新，模型
 * "digests appear stale" 的 reconcile 循环主因。
 */
class RailDigestSyncE2eTest {
    private static final class FakeModel extends Model {
        private int calls;

        private final List<String> invocations = new java.util.ArrayList<>();

        FakeModel() {
            super(ModelClientConfig.builder()
                    .clientId("digest-e2e").clientProvider("OpenAI")
                    .apiKey("fake").apiBase("fake").build(),
                    ModelRequestConfig.builder().modelName("fake-model").build());
        }

        @Override
        public CompletionStage<AssistantMessage> invoke(List<BaseMessage> messages, ModelInvokeOptions options) {
            calls++;
            invocations.add(snapshot(messages));
            if (calls == 1) {
                ToolCall write = ToolCall.builder().id("w1").type("function")
                        .name("write_artifact")
                        .arguments("{\"path\":\"out/v2a5.json\",\"content\":"
                                + "{\"baseline\":{\"file\":\"data/cand-k05.csv\","
                                + "\"rows\":50},\"marker\":\"V2-FRESH\"}}")
                        .build();
                return CompletableFuture.completedFuture(
                        AssistantMessage.builder().content("writing artifact")
                        .toolCalls(List.of(write)).build());
            }
            return CompletableFuture.completedFuture(AssistantMessage.builder().content("Task complete. DONE").build());
        }

        @Override
        public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages, ModelInvokeOptions options) {
            return List.<AssistantMessageChunk>of().iterator();
        }

        private static String snapshot(Object messages) {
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

    /**
     * write 后下一轮请求的 digest 钉块必须含写入的新内容（接线级）。
     *
     * @param work 工作目录
     */
    @Test
    void digestBlockReflectsWrittenContentNextRound(@TempDir Path work) {
        ReActAgent agent = new ReActAgent(AgentCard.builder().name("digest-e2e").build());
        if (agent.getConfig() instanceof ReActAgentConfig cfg) {
            cfg.configureMaxIterations(6);
        }
        FakeModel fake = new FakeModel();
        agent.setLlm(fake);
        agent.registerRail(new V2BenchE2eTest.BenchContextRail("sys", "", null));
        V2BenchE2eTest.registerBenchTool(agent, new WriteArtifactTool(work));

        agent.invoke("Do a task", null);

        assertThat(fake.calls).isGreaterThanOrEqualTo(2);
        assertThat(fake.invocations.get(1))
                .as("write 后下一轮请求须含 digest 钉块")
                .contains("[File digests]");
        assertThat(fake.invocations.get(1))
                .as("钉块须呈现写入的新内容（冻结旧版=staleness 复发）")
                .contains("V2-FRESH");
    }
}