/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.execution;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.skill.SkillOutput;
import com.moaagent.agent.support.InterruptRequests;
import com.moaagent.agent.support.Json;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;

import java.io.IOException;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 按候选能力类型选择执行器，准备委派参数并处理执行结果。
 *
 * @since 0.1.0
 */
public final class ExecutionEngine {
    private final Map<CandidateCard.Kind, Executor> executors;

    private Set<String> skillAgentIds = Set.of();

    private LocalAgentDelegate localDelegate;

    public ExecutionEngine(ExecutionResources resources) {
        this(Map.of(CandidateCard.Kind.AGENT, a2a(resources), CandidateCard.Kind.WORKFLOW, a2a(resources)));
    }

    public ExecutionEngine(ExecutionResources resources, String skillAgentId, LocalAgentDelegate localDelegate) {
        this(resources, Set.of(skillAgentId), localDelegate);
    }

    public ExecutionEngine(ExecutionResources resources, Set<String> skillAgentIds,
            LocalAgentDelegate localDelegate) {
        this(resources);
        if (skillAgentIds.isEmpty() || skillAgentIds.stream().anyMatch(String::isBlank)) {
            throw new IllegalArgumentException("本地 Skill Agent ID 不能为空");
        }
        this.skillAgentIds = Set.copyOf(skillAgentIds);
        this.localDelegate = java.util.Objects.requireNonNull(localDelegate);
    }

    public ExecutionEngine(Map<CandidateCard.Kind, Executor> executors) {
        this.executors = new EnumMap<>(CandidateCard.Kind.class);
        this.executors.putAll(executors);
    }

    /**
     * 根据已绑定 Skill 候选构造本地执行请求。
     *
     * @param card 能力候选定义
     * @param query 本次用户请求文本
     * @param sessionId 父请求会话标识
     * @param todoId 父规划中的任务标识
     * @param revision 当前规划版本
     * @return 根据已绑定 Skill 候选构造本地执行请求
     */
    public LocalExecutionRequest prepareLocal(CandidateCard card, String query, String sessionId, String todoId,
            int revision) {
        if (card.kind() != CandidateCard.Kind.SKILL || !supports(card)) {
            throw new IllegalArgumentException("Skill Agent 未获部署授权或未安装本地执行器");
        }
        return new LocalExecutionRequest(card.adapter(), card.id(), query, card.intent(), todoId, revision,
                sessionId + ":" + todoId, card.name());
    }

    /**
     * 校验本地执行器授权后启动 Skill 子智能体。
     *
     * @param session 当前请求所属会话
     * @param callId 本次工具调用标识
     * @param request 待处理请求
     * @return 校验本地执行器授权后启动 Skill 子智能体
     */
    public LocalAgentDelegate.Step startLocal(AgentSessionApi session, String callId, LocalExecutionRequest request) {
        if (localDelegate == null) {
            throw new IllegalStateException("未安装本地 Skill 执行器");
        }
        if (!skillAgentIds.contains(request.agentId())) {
            throw new IllegalArgumentException("Skill Agent 未获部署授权");
        }
        return localDelegate.start(session, callId, request);
    }

    /**
     * 将本次中断响应传递给本地 Skill 执行器。
     *
     * @param session 当前请求所属会话
     * @param callId 本次工具调用标识
     * @param answer 当前中断的响应内容
     * @return 将本次中断响应传递给本地 Skill 执行器
     */
    public LocalAgentDelegate.Step resumeLocal(AgentSessionApi session, String callId, Object answer) {
        if (localDelegate == null) {
            throw new IllegalStateException("未安装本地 Skill 执行器");
        }
        return localDelegate.resume(session, callId, answer);
    }

    /**
     * 判断当前部署是否支持候选指定的执行方式。
     *
     * @param card 能力候选定义
     * @return 是否满足所述条件
     */
    public boolean supports(CandidateCard card) {
        return card.kind() == CandidateCard.Kind.SKILL ? localDelegate != null && skillAgentIds.contains(card.adapter())
                : executors.containsKey(card.kind());
    }

    /**
     * 将已绑定任务转换为受控的远端执行请求。
     *
     * @param card 能力候选定义
     * @param query 本次用户请求文本
     * @param sessionId 父请求会话标识
     * @param todoId 父规划中的任务标识
     * @param revision 当前规划版本
     * @return 将已绑定任务转换为受控的远端执行请求
     * @throws IOException 执行所述操作失败时抛出
     * @throws InterruptedException 执行所述操作失败时抛出
     */
    public InterruptRequest dispatch(CandidateCard card, String query, String sessionId, String todoId,
            int revision) throws IOException, InterruptedException {
        if (card.kind() == CandidateCard.Kind.SKILL) {
            throw new IllegalStateException("SKILL 必须使用本地函数调用，不能生成委派中断");
        }
        Executor executor = executors.get(card.kind());
        if (executor == null) {
            throw new IllegalStateException("未安装执行器: " + card.kind());
        }
        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("query", query);
        envelope.put("intent", card.intent());
        String executionKey = sessionId + ":" + todoId;
        envelope.put("idempotencyKey", executionKey);
        InterruptRequest request = executor.prepare(card, envelope);
        if ("a2a_delegate".equals(request.getExtraFields().get("_interrupt_kind"))) {
            // Keep the execution key stable across retries; planning details stay in runtime context.
            request.setMessage(Json.write(Map.of("query", query, "intent", card.intent(),
                    "idempotencyKey", executionKey)));
            Map<String, Object> context = new LinkedHashMap<>(request.getExtraFields());
            context.put("todoId", todoId);
            context.put("planRevision", revision);
            request.getExtraFields().putAll(context);
        }
        return request;
    }

    /**
     * 规范执行结果，防止将缺失的 Skill 终态误报为成功。
     *
     * @param candidate 已选择的能力候选
     * @param answer 当前中断的响应内容
     * @return 规范执行结果，防止将缺失的 Skill 终态误报为成功
     */
    public String normalizeResult(CandidateCard candidate, Object answer) {
        if (candidate.kind() == CandidateCard.Kind.SKILL && localDelegate != null) {
            Map<String, Object> result = SkillOutput.result(answer);
            return Json.write(result.isEmpty()
                    ? Map.of("success", false, "status", "failed", "error", "MISSING_SKILL_OUTCOME") : result);
        }
        return answer instanceof String text ? text : Json.write(answer);
    }

    private static Executor a2a(ExecutionResources resources) {
        return (candidate, envelope) -> {
            // Preserve configured resource preparation and validation without expanding the remote business payload.
            resources.prepare(candidate);
            return InterruptRequests.create(Json.write(envelope), Map.of(
                    "_interrupt_kind", "a2a_delegate", "agentName", candidate.adapter()), Map.of(), "");
        };
    }

    /**
     * 定义候选能力的执行准备及结果处理接口。
     *
     * @since 0.1.0
     */
    @FunctionalInterface
    public interface Executor {
        /**
         * 为已绑定候选准备资源和远端委派中断。
         *
         * @param candidate 已选择的能力候选
         * @param envelope 委派所需的请求参数
         * @return 为已绑定候选准备资源和远端委派中断
         * @throws IOException 执行所述操作失败时抛出
         * @throws InterruptedException 执行所述操作失败时抛出
         */
        InterruptRequest prepare(CandidateCard candidate, Map<String, Object> envelope)
                throws IOException, InterruptedException;
    }
}
