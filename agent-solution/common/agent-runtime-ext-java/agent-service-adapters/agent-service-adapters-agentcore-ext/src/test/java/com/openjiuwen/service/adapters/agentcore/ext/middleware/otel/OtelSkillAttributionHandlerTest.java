/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.SessionContextHolder;
import com.openjiuwen.core.session.tracer.TraceAgentSpan;
import com.openjiuwen.extensions.tracerotel.OtelTracerConfig;
import com.openjiuwen.service.spec.ext.skill.SkillDirectoryBridge;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Skill 归属属性端到端（issue #420）：工具 span 按路径归因携带
 * {@code openjiuwen.skill.name}；chain span 不携带装载清单（多实例下无可靠
 * tracer 侧身份，装载清单属性暂缓，见评审二轮）；未发布 skill 目录时属性缺省。
 */
class OtelSkillAttributionHandlerTest {
    @TempDir
    Path tempDir;

    private final InMemorySpanExporter exporter = InMemorySpanExporter.create();

    @AfterEach
    void clearState() {
        SkillDirectoryBridge.clear();
        SessionContextHolder.setCurrentSession(null);
    }

    private AgentSessionApi sessionOf(String id) {
        return new AgentSession() {
            @Override
            public String getSessionId() {
                return id;
            }

            @Override
            public Object getState(String key) {
                return null;
            }

            @Override
            public void updateState(Map<String, Object> state) {
            }
        };
    }

    @Test
    void toolSpanCarriesSkillNameChainOmitsList() throws Exception {
        Path skills = tempDir.resolve("skills");
        Path skillDir = skills.resolve("dp-knapsack");
        Files.createDirectories(skillDir);
        Files.writeString(skillDir.resolve("SKILL.md"), "---\ndescription: knapsack\n---\n");
        SkillDirectoryBridge.register(skills);

        List<SpanData> spans = produceSpans("python " + skills.toString().replace('\\', '/')
                + "/dp-knapsack/scripts/solve.py --capacity 50");
        SpanData chainSpan = byPrefix(spans, "chain.");
        SpanData toolSpan = byPrefix(spans, "tool.");
        assertThat(chainSpan.getAttributes().get(AttributeKey.stringKey("openjiuwen.agent.skills"))).isNull();
        assertThat(toolSpan.getAttributes().get(AttributeKey.stringKey("openjiuwen.skill.name")))
                .isEqualTo("dp-knapsack");
    }

    @Test
    void noPublishedSkillDirsOmitsSkillAttributes() throws Exception {
        List<SpanData> spans = produceSpans("python /tmp/elsewhere/solve.py");
        SpanData chainSpan = byPrefix(spans, "chain.");
        SpanData toolSpan = byPrefix(spans, "tool.");
        assertThat(chainSpan.getAttributes().get(AttributeKey.stringKey("openjiuwen.agent.skills"))).isNull();
        assertThat(toolSpan.getAttributes().get(AttributeKey.stringKey("openjiuwen.skill.name"))).isNull();
    }

    private List<SpanData> produceSpans(String command) throws IOException {
        OtelTracerConfig config = OtelTracerConfig.builder()
                .exporterType("otlp").exporterEndpoint("http://localhost:4317")
                .serviceName("edp-agent").isRedactionEnabled(false).maxAttrLength(-1).build();
        SdkTracerProvider provider = OtelSdkFactory.createProvider(config, exporter, "inst-skill");
        OtelJsonAgentHandler handler = new OtelJsonAgentHandler(provider.get("skill"), config,
                new SkillAttributionResolver());

        SessionContextHolder.setCurrentSession(sessionOf("conv-skill"));

        TraceAgentSpan chain = new TraceAgentSpan("trace-skill", "inv-1", "");
        chain.setInvokeType("chain");
        chain.setName("EDPAgent");
        chain.setChildInvokesId(List.of("inv-2"));
        TraceAgentSpan tool = new TraceAgentSpan("trace-skill", "inv-2", "inv-1");
        tool.setInvokeType("plugin");
        tool.setName("bash");

        handler.onChainStart(chain, Map.of("query", "解背包"), Map.of("class_name", "EDPAgent"));
        handler.onPluginStart(tool, Map.of("inputs", Map.of("command", command)), Map.of("class_name", "bash"));
        handler.onPluginEnd(tool, Map.of("code", 0));
        handler.onChainEnd(chain, Map.of("answer", "220"));

        provider.forceFlush().join(5, TimeUnit.SECONDS);
        List<SpanData> spans = exporter.getFinishedSpanItems();
        provider.close();
        return spans;
    }

    private static SpanData byPrefix(List<SpanData> spans, String prefix) {
        return spans.stream().filter(s -> s.getName().startsWith(prefix)).findFirst()
                .orElseThrow(() -> new AssertionError("no span named " + prefix + "*"));
    }
}
