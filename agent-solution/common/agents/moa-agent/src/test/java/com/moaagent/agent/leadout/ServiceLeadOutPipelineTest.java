/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.leadout.skill.LeadOutModelContext;
import com.moaagent.agent.support.Json;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * ServiceLeadOutPipelineTest
 *
 * @since 2026-10-06
 */
class ServiceLeadOutPipelineTest {
    @Test
    void explicitMetadataFromEarlierCompletedTaskWinsWithoutCallingSkill() {
        var called = new AtomicInteger();
        var context = context("{\"metadata\":{\"leadOut\":{\"source\":\"L2\",\"items\":["
                + "{\"capabilityId\":\"cap.next\",\"hint\":\"下一项\"}]}}}");
        var resolver = new CompositeServiceLeadOutResolver(List.of(new DefaultServiceLeadOutResolver(), input -> {
            called.incrementAndGet();
            return Optional.empty();
        }));
        var result = resolver.resolve(context).orElseThrow();
        assertThat(result.items()).hasSize(1);
        assertThat(result.source()).isEqualTo("L2");
        assertThat(result.trigger().taskId()).isEqualTo("task-last");
        assertThat(called).hasValue(0);
    }

    @Test
    void invalidExplicitAndFailedSkillFallBackToRules() {
        var rule = new RuleServiceLeadOutResolver.Rule("cap.done", List.of(
                new ServiceLeadOutItem("cap.next", "untrusted title", "后续服务", "internal_operation", "HIGH")));
        var resolver = new CompositeServiceLeadOutResolver(List.of(new DefaultServiceLeadOutResolver(), context -> {
            throw new IllegalStateException("unavailable");
        }, new RuleServiceLeadOutResolver(List.of(rule))));
        var result = resolver.resolve(context("{\"leadOut\":{\"items\":[{\"capabilityId\":\"unknown\"}]}}"))
                .orElseThrow();
        assertThat(result.items().get(0)).isEqualTo(new ServiceLeadOutItem("cap.next", "后续服务", "后续服务",
                "BUTTON", "LOW"));
    }

    @Test
    void modelSeesOnlyAllowlistedFactsAndBusinessContributedHistory() {
        var projection = new LeadOutModelContext(List.of("userAgent"), List.of("data.status"),
                context -> Map.of("history", List.of("公开摘要")), 64000);
        String input = projection.project(context("{\"data\":{\"status\":\"success\",\"token\":\"secret\"}}"));
        assertThat(input).contains("success", "公开摘要", "mobile").doesNotContain("secret", "adapter", "intent",
                "credential");
        assertThat(Json.object(input)).doesNotContainKey("conversationId");
        assertThatThrownBy(() -> new LeadOutModelContext(List.of(), List.of(), context -> Map.of(), 1)
                .project(context("{}"))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void frameworkRebuildsSchemaAndTrigger() {
        var unsafe = new ServiceLeadOut("script.py", "a2a_delegate", new ServiceLeadOutTrigger("adapter", "x", "x"),
                List.of(new ServiceLeadOutItem("cap.next", "wrong", "提示", "script", "HIGH")));
        var result = ServiceLeadOutPolicy.filter(unsafe, context("{}"));
        assertThat(result.schema()).isEqualTo(ServiceLeadOut.SCHEMA);
        assertThat(result.source()).isEqualTo("BUSINESS");
        assertThat(result.trigger().taskId()).isEqualTo("task-last");
        assertThat(result.items().get(0).title()).isEqualTo("后续服务");
    }

    private static ServiceLeadOutContext context(String earlierResult) {
        var card = new CandidateCard("cap.next", "后续服务", "服务说明", List.of(), List.of(), "adapter", "intent",
                CandidateCard.Risk.LOW, null, CandidateCard.Kind.AGENT);
        return new ServiceLeadOutContext("sid", "办理", "task-last", "当前任务", "cap.last", "当前任务", "{}",
                List.of(new CompletedTask("task-first", "已办任务", "cap.done", "已办任务", "SUCCEEDED", earlierResult,
                        Json.object(earlierResult).containsKey("metadata")
                                ? Json.object(Json.object(earlierResult).get("metadata")) : Json
                                        .object(earlierResult))),
                List.of("cap.done", "cap.last"), List.of(card),
                Map.of("userAgent", "mobile", "credential", "secret"), "", "moa");
    }
}
