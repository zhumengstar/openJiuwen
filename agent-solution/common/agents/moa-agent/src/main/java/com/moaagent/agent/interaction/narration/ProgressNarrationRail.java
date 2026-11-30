/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.interaction.narration;

import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.function.Function;

/**
 * 单次模型调用的等待与请求展示生命周期；只使用宿主提供的只读上下文。
 * 第一阶段模型内容按黑盒处理；未来真实可见增量出现时需由流出口抢占话术。
 *
 * @since 0.1.0
 */
public final class ProgressNarrationRail extends AgentRail {
    private static final Logger LOGGER = LoggerFactory.getLogger(ProgressNarrationRail.class);

    private final ProgressNarrationCoordinator progress;
    private final NarrationStage stage;
    private final Function<AgentSessionApi, Map<String, String>> context;

    /**
     * 创建使用空展示上下文的模型等待阶段话术轨道。
     *
     * @param progress 统一播放服务
     * @param stage 宿主的模型等待阶段；本地 Skill 使用独立的业务进度 Rail
     */
    public ProgressNarrationRail(ProgressNarrationCoordinator progress, NarrationStage stage) {
        this(progress, stage, session -> Map.of());
    }

    /**
     * 创建由宿主提供只读展示字段的模型等待阶段话术轨道；通用播放轨道不解析规划快照。
     *
     * @param progress 统一播放服务
     * @param stage 宿主的模型等待阶段
     * @param context 提供请求级只读展示字段的函数
     */
    public ProgressNarrationRail(ProgressNarrationCoordinator progress, NarrationStage stage,
            Function<AgentSessionApi, Map<String, String>> context) {
        java.util.Objects.requireNonNull(stage);
        this.progress = progress;
        this.stage = stage;
        this.context = java.util.Objects.requireNonNull(context);
    }

    @Override
    public int getPriority() {
        return 3000;
    }

    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        progress.beginRequest(ctx.getSession());
    }

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        if (!progress.enabled() || ctx.hasForceFinishRequest()) {
            return;
        }
        Map<String, String> attributes = new java.util.LinkedHashMap<>();
        try {
            Map<String, String> resolved = context.apply(ctx.getSession());
            if (resolved != null) {
                attributes.putAll(resolved);
            }
        } catch (IllegalArgumentException | IllegalStateException exception) {
            LOGGER.debug("[MOA-PROGRESS] action=context_unavailable stage={} errorType={}", stage,
                    exception.getClass().getSimpleName());
        }
        progress.startOnce(ctx.getSession(), stage, attributes);
    }

    @Override
    public void afterModelCall(AgentCallbackContext ctx) {
        progress.stop(ctx.getSession(), "completed");
    }

    @Override
    public void onModelException(AgentCallbackContext ctx) {
        progress.stop(ctx.getSession(), "failed");
    }

    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        progress.stop(ctx.getSession(), "tool_handoff");
    }

    @Override
    public void onToolException(AgentCallbackContext ctx) {
        progress.stop(ctx.getSession(), "interrupted_or_failed");
    }

    @Override
    public void afterInvoke(AgentCallbackContext ctx) {
        progress.endRequest(ctx.getSession(), "request_finished");
    }
}
