/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.guardrail;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.toolguardrail.interrupt.GuardrailCancelResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;

import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 确认载荷的剥除、来路三条校验与落通道。
 *
 * <p>本校验从各 agent 上移到运行时通用入口后，这组用例也随之搬来：漏掉任何一条的后果都是
 * 一条普通请求就能替用户放行会话里尚未消费的挂起调用。</p>
 *
 * @since 0.1.1
 */
class GuardrailConfirmationHandoffTest {
    @Test
    void anAllowConfirmationIsStrippedAndHandedToThePermissionRail() {
        ServeRequest request = resumeRequest(Map.of("action", "allow", "tool_call_id", "call-1"));

        GuardrailConfirmationHandoff.Outcome outcome = GuardrailConfirmationHandoff.apply(request);

        assertThat(outcome).isEqualTo(GuardrailConfirmationHandoff.Outcome.RESUMED);
        assertThat(request.lastUserParts()).noneMatch(part -> "data".equals(part.get("kind")));
        assertThat(request.getMetadata().get("runtime.remoteToolResults"))
                .asInstanceOf(InstanceOfAssertFactories.MAP).containsOnlyKeys("call-1");
    }

    @Test
    void aConfirmationOnARequestThatIsNotAResumeIsStrippedAndIgnored() {
        // 不带 Task 标识的接入形态走不到服务端的续跑回填；此时消息里出现确认字段，不受理。
        ServeRequest request = resumeRequest(Map.of("action", "allow", "tool_call_id", "call-x"));
        request.setMetadata(new LinkedHashMap<>());

        GuardrailConfirmationHandoff.apply(request);

        assertThat(request.lastUserParts()).noneMatch(part -> "data".equals(part.get("kind")));
        assertThat(request.getMetadata()).doesNotContainKey("runtime.remoteToolResults");
    }

    @Test
    void aConfirmationIsIgnoredWhenThePendingInterruptIsOfAnotherKind() {
        ServeRequest request = resumeRequest(Map.of("action", "allow", "tool_call_id", "call-x"));
        Map<String, Object> metadata = new LinkedHashMap<>();
        Map<String, Object> interrupt = new LinkedHashMap<>();
        interrupt.put("toolCallId", "call-x");
        interrupt.put("context", Map.of("_interrupt_kind", "a2a_delegate"));
        metadata.put("_interrupt", interrupt);
        request.setMetadata(metadata);

        GuardrailConfirmationHandoff.apply(request);

        assertThat(request.lastUserParts()).noneMatch(part -> "data".equals(part.get("kind")));
        assertThat(request.getMetadata()).doesNotContainKey("runtime.remoteToolResults");
    }

    @Test
    void aConfirmationTargetingACallOutsideThePendingSetIsIgnored() {
        // 用户确认了 A、客户端把它投给 B：B 不在服务端记录的待确认清单里，不受理。
        ServeRequest request = resumeRequest(Map.of("action", "cancel", "tool_call_id", "call-b"));
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("_interrupt", pendingAsk("call-a"));
        request.setMetadata(metadata);

        // 用取消来投：未通过校验的取消不能让 Task 进入取消终态。
        assertThat(GuardrailConfirmationHandoff.apply(request)).isEqualTo(GuardrailConfirmationHandoff.Outcome.NONE);

        assertThat(request.lastUserParts()).noneMatch(part -> "data".equals(part.get("kind")));
        assertThat(request.getMetadata()).doesNotContainKey("runtime.remoteToolResults");
    }

    @Test
    void aConfirmationTargetingOneOfSeveralPendingAsksIsAccepted() {
        // 同轮多个中断时各中断退到 items 之下；确认只要属于清单即可，不要求覆盖全部。
        ServeRequest request = resumeRequest(Map.of("action", "allow", "tool_call_id", "call-b"));
        Map<String, Object> metadata = new LinkedHashMap<>();
        Map<String, Object> batch = new LinkedHashMap<>();
        batch.put("items", List.of(pendingAsk("call-a"), pendingAsk("call-b")));
        metadata.put("_interrupt", batch);
        request.setMetadata(metadata);

        GuardrailConfirmationHandoff.apply(request);

        assertThat(request.getMetadata().get("runtime.remoteToolResults"))
                .asInstanceOf(InstanceOfAssertFactories.MAP).containsOnlyKeys("call-b");
    }

    @Test
    void aCancelTravelsTheSameResumeChannelAsARefusal() {
        // 取消不另开通道：同样剥除、同样过三条来路校验、同样落入定向恢复通道，由护栏在重放里停下循环。
        ServeRequest request = resumeRequest(
                Map.of("action", "cancel", "tool_call_id", "call-2", "feedback", "算了"));

        GuardrailConfirmationHandoff.Outcome outcome = GuardrailConfirmationHandoff.apply(request);

        // 通道相同，但入口要记住这是一次取消：本轮结束后 Task 还得迁到取消终态。
        assertThat(outcome).isEqualTo(GuardrailConfirmationHandoff.Outcome.CANCELLED);
        assertThat(request.lastUserParts()).noneMatch(part -> "data".equals(part.get("kind")));
        assertThat(request.getMetadata().get("runtime.remoteToolResults"))
                .asInstanceOf(InstanceOfAssertFactories.MAP)
                .hasEntrySatisfying("call-2", input -> assertThat(input).isInstanceOf(GuardrailCancelResponse.class));
    }

    @Test
    void anIllegalConfirmationIsStrippedButActedOnByNobody() {
        ServeRequest request = resumeRequest(Map.of("action", "approve", "tool_call_id", "call-3"));

        GuardrailConfirmationHandoff.apply(request);

        // 剥除无条件发生：非法动作同样不能留在模型输入里。
        assertThat(request.lastUserParts()).noneMatch(part -> "data".equals(part.get("kind")));
        assertThat(request.getMetadata()).doesNotContainKey("runtime.remoteToolResults");
    }

    @Test
    void everyConfirmationPartIsStrippedWhenMoreThanOneArrives() {
        ServeRequest request = resumeRequest(Map.of("action", "allow", "tool_call_id", "call-a"));
        // 再塞一份：只剥第一份会让第二份原样进入模型上下文
        Map<String, Object> second = new LinkedHashMap<>();
        second.put("kind", "data");
        second.put("data", Map.of("guardrail_confirm", Map.of("action", "cancel", "tool_call_id", "call-b")));
        confirmParts(request).add(second);

        GuardrailConfirmationHandoff.apply(request);

        assertThat(request.lastUserParts()).noneMatch(part -> "data".equals(part.get("kind")));
        // 多份确认无法判断以哪份为准，一律不受理
        assertThat(request.getMetadata()).doesNotContainKey("runtime.remoteToolResults");
    }

    @Test
    void aRequestWithoutAConfirmationIsLeftUntouched() {
        ServeRequest request = resumeRequest(null);

        GuardrailConfirmationHandoff.apply(request);

        assertThat(request.lastUserParts()).hasSize(1);
        assertThat(request.getMetadata()).doesNotContainKey("runtime.remoteToolResults");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> confirmParts(ServeRequest request) {
        return (List<Map<String, Object>>) request.getMessages().get(0).get("parts");
    }

    private static ServeRequest resumeRequest(Map<String, Object> confirm) {
        List<Map<String, Object>> parts = new ArrayList<>();
        Map<String, Object> textPart = new LinkedHashMap<>();
        textPart.put("kind", "text");
        textPart.put("text", "ok");
        parts.add(textPart);
        if (confirm != null) {
            Map<String, Object> dataPart = new LinkedHashMap<>();
            dataPart.put("kind", "data");
            dataPart.put("data", Map.of("guardrail_confirm", confirm));
            parts.add(dataPart);
        }
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "user");
        message.put("content", "ok");
        message.put("parts", parts);

        ServeRequest request = new ServeRequest();
        request.setMessages(new ArrayList<>(List.of(message)));
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (confirm != null && confirm.get("tool_call_id") != null) {
            metadata.put("_interrupt", pendingAsk(String.valueOf(confirm.get("tool_call_id"))));
        }
        request.setMetadata(metadata);
        return request;
    }

    private static Map<String, Object> pendingAsk(String toolCallId) {
        Map<String, Object> interrupt = new LinkedHashMap<>();
        interrupt.put("toolCallId", toolCallId);
        interrupt.put("context", Map.of("_interrupt_kind", "tool_permission_ask"));
        return interrupt;
    }
}
