/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.customrest;

import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;

import org.a2aproject.sdk.spec.StreamingEventKind;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;

import java.util.Map;
import java.util.Set;

/**
 * 控制 MOA Custom REST 流式出口中事件内容对前端的可见性。
 *
 * <p>隐藏主模型增量、Skill 内部结果和内部委派的普通输出，保留显式业务事件及必要的输入、表单、鉴权交互。
 * 隐藏内容以空 task_output 占位，不改变底层 A2A 事件、任务状态或执行结果。</p>
 *
 * <p>本策略不负责 Skill 调度、中断恢复或任务结束判定，也不应用于原生 A2A 出口。</p>
 *
 * @since 0.1.0
 */
final class MoaFrontendEventVisibilityPolicy {
    private static final Set<String> INTERACTION = Set.of("interrupt_start", "task_input_required",
            "task_auth_required",
            "form", "auth", "input_required", "auth_required");

    /**
     * 过滤已经扁平化的前端事件；localTasks 仅记录当前流内需要过滤输出的 Skill 内部远端任务，
     * 不作为中断恢复或执行调度的状态。
     *
     * @param event 原始流式事件
     * @param flat 已扁平化的前端事件
     * @param localTasks 当前流中 Skill 内部远端任务的标识集合
     * @return 可见事件或不含内部内容的占位事件
     */
    Map<String, Object> filter(StreamingEventKind event, Map<String, Object> flat, Set<String> localTasks) {
        String name = String.valueOf(flat.get("event"));
        if (!com.moaagent.agent.skill.SkillOutput.result(flat.get("content")).isEmpty()) {
            return hidden();
        }
        if ("controller_output".equals(name)) {
            String control = com.moaagent.agent.support.Json.write(flat.get("data"));
            if (control.contains(com.moaagent.agent.execution.local.LocalDelegationIds.LOCAL_CONTEXT)
                    || control.contains("native_skill_v1")) {
                return hidden();
            }
        }
        Map<?, ?> projection = Map.of();
        if (event instanceof TaskArtifactUpdateEvent update && update.artifact() != null
                && update.artifact().metadata() != null
                && update.artifact().metadata().get(RemoteAgentCaller.AGENT_EVENT_METADATA) instanceof Map<?, ?>
                        value) {
            projection = value;
        }
        boolean remote = !projection.isEmpty();
        if (!remote && Set.of("llm_output", "llm_reasoning").contains(name)) {
            return hidden();
        }
        if ("delegation".equals(projection.get("type")) && projection.get("toolCallId") instanceof String call
                && call.startsWith(com.moaagent.agent.execution.local.LocalDelegationIds.PREFIX)) {
            localTasks.add(reference(projection.get("target")));
            return hidden();
        }
        boolean localChild = localTasks.contains(reference(projection.get("source")));
        if (remote && localChild) {
            return INTERACTION.contains(name) || interactiveMessage(flat) ? flat : hidden();
        }
        return flat;
    }

    private static String reference(Object value) {
        return value instanceof Map<?, ?> ref ? ref.get("agentId") + ":" + ref.get("taskId") : "";
    }

    private static boolean interactiveMessage(Map<String, Object> flat) {
        if (!"message".equals(flat.get("event")) || !(flat.get("data") instanceof Map<?, ?> data)) {
            return false;
        }
        return Set.of("form", "input", "auth").contains(String.valueOf(data.get("node_type")));
    }

    private static Map<String, Object> hidden() {
        return Map.of("event", "task_output", "content", "");
    }
}
