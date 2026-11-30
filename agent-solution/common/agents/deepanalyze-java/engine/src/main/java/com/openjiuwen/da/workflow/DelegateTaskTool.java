/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import com.openjiuwen.agents.orchestration.MemberActivity;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.da.toolcontext.DaToolContext;
import com.openjiuwen.da.toolcontext.DaToolContextHolder;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * delegate_task 工具——委托子任务（1030 §二.7 三件套第二件）。
 *
 * <p>入参 {@code goal}；出参 {@code task_id}（异步提交即返回——进度与产物经
 * task_output 查询）。执行体注入：生产为成员 agent（宿主 backend），测试为桩。</p>
 *
 * <p>执行体照原版 DA 当作单成员工作流对外报告进度：出参另带 {@code workflow_id}，运行期间以 workflow_event 推
 * workflow_start（teamName=delegate，mode=single）、成员 {@value #AGENT_ID} 的开始 / 工具调用 / 结果 / 结束和
 * workflow_complete（{@link DaWorkflowEvents}）；执行体收到的任务与工具调用记进活动记录，task_output 附摘要、
 * subagent_transcript 按 task_id 查全文。</p>
 *
 * @since 0.1.3
 */
public final class DelegateTaskTool extends Tool {
    /** 工具 id。 */
    public static final String TOOL_ID = "delegate_task";

    /** 进度事件里执行体的成员 id（原版 DA 同名）。 */
    static final String AGENT_ID = "delegate-agent";

    private static final String AGENT_ROLE = "子Agent";

    private final DaTaskBoard board;
    private final Function<String, String> delegate;

    /**
     * 构造工具。
     *
     * @param board 任务板（共享单例）
     * @param delegate 执行体（goal → 产物文本；{@link DaWorkflowRunner.Delegate} 时另记工具调用）
     */
    public DelegateTaskTool(final DaTaskBoard board, final Function<String, String> delegate) {
        super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                .description("Delegate a subtask to a capable agent. Input the goal; returns a task_id "
                        + "immediately — poll progress and fetch the output with task_output; "
                        + "subagent_transcript with the task_id shows the sub-agent's tool calls.")
                .inputParams(Map.of("type", "object",
                        "properties", Map.of("goal",
                                Map.of("type", "string", "description", "The subtask goal")),
                        "required", List.of("goal")))
                .build());
        this.board = board;
        this.delegate = delegate;
    }

    @Override
    public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
        String goal = args.get("goal") instanceof String s ? s : "";
        if (goal.isBlank()) {
            return ToolOutput.builder().success(false).error("goal is required").build();
        }
        // 执行体在任务板线程池里构建与执行：带上发起方会话，执行体的工具才落到本会话
        Optional<DaToolContext> caller = DaToolContextHolder.get();
        String owner = DaOrchestrationScope.currentKey();
        String workflowId = "wf-" + System.nanoTime();
        String taskId = board.submitTracked(id -> {
            DaWorkflowEvents events = DaWorkflowEvents.start(owner, workflowId,
                    new DaWorkflowEvents.StartInfo("delegate", "single", goal, 1));
            MemberActivity activity = new MemberActivity(null, AGENT_ID, AGENT_ROLE, events.listener());
            return new DaTaskBoard.Tracked(() -> run(caller, goal, activity, events), activity);
        });
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", "submitted");
        data.put("task_id", taskId);
        data.put("workflow_id", workflowId);
        return ToolOutput.builder().success(true).data(data).build();
    }

    @Override
    public Iterator<Object> stream(final Map<String, Object> args, final Map<String, Object> kwargs) {
        return List.of(invoke(args, kwargs)).iterator();
    }

    private String run(final Optional<DaToolContext> caller, final String goal, final MemberActivity activity,
            final DaWorkflowEvents events) {
        caller.ifPresent(DaToolContextHolder::set);
        long startNanos = System.nanoTime();
        try {
            return activity.record(goal, List.of(), () -> delegate instanceof DaWorkflowRunner.Delegate tracked
                    ? tracked.apply(goal, activity) : delegate.apply(goal));
        } finally {
            DaToolContextHolder.clear();
            events.complete(activity.status(), java.time.Duration.ofNanos(System.nanoTime() - startNanos).toMillis(),
                    1);
        }
    }
}
