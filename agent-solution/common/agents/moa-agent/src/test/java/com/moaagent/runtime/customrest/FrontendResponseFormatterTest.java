/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.customrest;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.moaagent.agent.interaction.FrontendEventType;
import com.moaagent.agent.interaction.OutputEvent;
import com.moaagent.agent.support.Json;
import com.openjiuwen.service.app.custom.rest.CustomRestProtocolAdapter;

import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 验证 FrontendResponseFormatter 的行为与回归场景。
 *
 * @since 0.1.0
 */
class FrontendResponseFormatterTest {
    @Test
    void structuredContentReachesFormatterWithoutStringConversion() {
        var content = Map.of("capacity", 100);
        var output = new OutputEvent("message", Map.of("content", content));
        var artifact = new Artifact("structured", null, null, List.of(new DataPart(Json.object(Json.write(
                output.toOutputSchema(0))))), null, null);
        var adapter = new MoaCustomRestAdapter(new ObjectMapper());
        var response = adapter.fromA2AStreamEvent(new TaskArtifactUpdateEvent("task", artifact, "visit",
                false, true, null), context());
        assertThat(Json.object(Json.object(response.data()).get("custom_rsp_data")))
                .containsEntry("content", content);
    }

    @Test
    void nonStreamingTaskUsesTheSameFormatter() {
        List<FrontendResponseFormatter.Request> seen = new ArrayList<>();
        var adapter = new MoaCustomRestAdapter(new ObjectMapper(),
                request -> {
                    seen.add(request);
                    return new FrontendResponseFormatter.Response("message", "完成", Map.of("result", "完成"), null);
                });
        var task = org.mockito.Mockito.mock(org.a2aproject.sdk.spec.Task.class);
        org.mockito.Mockito.when(task.id()).thenReturn("task");
        org.mockito.Mockito.when(task.contextId()).thenReturn("visit");
        assertThat(adapter.fromA2ATask(task, context())).isEqualTo(Map.of("result", "完成"));
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).sseType()).isNull();
        assertThat(seen.get(0).output().data()).containsEntry("taskId", "task");
    }

    @Test
    void customFormatPreservesSemanticsAndHidesInternalFields() {
        FrontendResponseFormatter formatter = request -> new FrontendResponseFormatter.Response("message",
                request.output().content(), Map.of("message", request.output().content()), "business-message");
        var adapter = new MoaCustomRestAdapter(new ObjectMapper(), formatter);
        var context = context();
        adapter.toA2ARequest(context);
        var fields = Map.<String, Object>of("content", "需要查容量吗？", "data", Map.of("serviceLeadOut",
                Map.of("token", "private-token", "offers", List.of(Map.of("declineResponse", "L2拒绝回复")))));
        var output = OutputEvent.of(FrontendEventType.SERVICE_LEAD_OUT, fields);
        var artifact = new Artifact("offer", null, null, List.of(new DataPart(Json.object(Json.write(
                output.toOutputSchema(0))))), Map.of("source", "l1"), null);
        var response = adapter.fromA2AStreamEvent(new TaskArtifactUpdateEvent("task", artifact, "visit",
                false, true, null), context);
        assertThat(response.data()).isEqualTo(Map.of("message", "需要查容量吗？"));
        assertThat(Json.write(response)).contains("business-message").doesNotContain("private-token", "L2拒绝回复");
    }

    @Test
    void errorsUseSameFormatterInBothDeliveryModes() {
        List<FrontendResponseFormatter.Request> seen = new ArrayList<>();
        var adapter = new MoaCustomRestAdapter(new ObjectMapper(),
                request -> {
                    seen.add(request);
                    return new FrontendResponseFormatter.Response("failure", request.error(),
                            Map.of("problem", request.error()), request.sseType());
                });
        var error = new CustomRestProtocolAdapter.CustomRestError(500, "failed", "暂不可用");
        assertThat(adapter.fromError(error, context())).isEqualTo(Map.of("problem", "暂不可用"));
        assertThat(adapter.fromStreamError(error, context()).data()).isEqualTo(Map.of("problem", "暂不可用"));
        assertThat(seen).hasSize(2).allSatisfy(request -> {
            assertThat(request.success()).isFalse();
            assertThat(request.output().data()).containsEntry("httpStatus", 500);
        });
    }

    @Test
    void formatterReceivesOnlyVisibleOutput() {
        List<FrontendResponseFormatter.Request> seen = new ArrayList<>();
        var fallback = new DefaultFrontendResponseFormatter();
        var adapter = new MoaCustomRestAdapter(new ObjectMapper(),
                request -> {
                    seen.add(request);
                    return fallback.format(request);
                });
        var artifact = new Artifact("private", null, null, List.of(new DataPart(Map.of("type", "llm_output",
                "payload", Map.of("content", "private-model-text")))), null, null);
        adapter.fromA2AStreamEvent(new TaskArtifactUpdateEvent("task", artifact, "visit", false, true, null),
                context());
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).output().type()).isEqualTo("task_output");
        assertThat(Json.write(seen.get(0).output())).doesNotContain("private-model-text");
    }

    @Test
    void formatsMultipleAnswersAndErrorsIndependently() {
        var adapter = new MoaCustomRestAdapter(new ObjectMapper());
        var context = new CustomRestProtocolAdapter.Context(Map.of(),
                Map.of("agent_id", "l1", "conversation_id", "visit"), Map.of(),
                Map.of("input", "查容量，再分配工时", "stream", true));
        adapter.toA2ARequest(context);
        List<String> answers = List.of("容量为100单位", "分配工时完成");
        for (int index = 0; index < answers.size(); index++) {
            var output = new OutputEvent("message", Map.of("content", answers.get(index)));
            var artifact = new Artifact("reply-" + index, null, null,
                    List.of(new DataPart(Json.object(Json.write(output.toOutputSchema(index))))), null, null);
            var response = adapter.fromA2AStreamEvent(new TaskArtifactUpdateEvent("task", artifact, "visit",
                    false, true, null), context);
            assertThat(Json.object(Json.object(response.data()).get("custom_rsp_data")))
                    .containsEntry("content", answers.get(index));
        }
        var error = new CustomRestProtocolAdapter.CustomRestError(500, "failed", "暂不可用");
        var response = adapter.fromStreamError(error, context);
        assertThat(Json.object(response.data())).containsEntry("success", false);
    }

    @Test
    void businessFormatterOverridesDefaultBean() {
        var runner = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(MoaCustomRestConfiguration.class))
                .withBean(ObjectMapper.class, ObjectMapper::new)
                .withPropertyValues("openjiuwen.service.custom-rest.query-path=/query");
        runner.run(context -> assertThat(context).hasNotFailed().hasSingleBean(FrontendResponseFormatter.class));
        FrontendResponseFormatter custom = request -> new DefaultFrontendResponseFormatter().format(request);
        runner.withBean(FrontendResponseFormatter.class, () -> custom).run(context -> {
            assertThat(context).hasNotFailed().hasSingleBean(FrontendResponseFormatter.class)
                    .hasSingleBean(CustomRestProtocolAdapter.class);
            assertThat(context.getBean(FrontendResponseFormatter.class)).isSameAs(custom);
        });
    }

    private static CustomRestProtocolAdapter.Context context() {
        return new CustomRestProtocolAdapter.Context(Map.of(), Map.of("agent_id", "l1", "conversation_id", "visit"),
                Map.of(), Map.of("input", "查容量", "stream", true));
    }
}
