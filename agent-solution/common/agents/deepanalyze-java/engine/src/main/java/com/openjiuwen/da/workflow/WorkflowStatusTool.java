/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import com.openjiuwen.agents.orchestration.MemberActivity;
import com.openjiuwen.agents.orchestration.RunTranscripts;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * workflow_status 工具——查询后台工作流状态/列表（原版 62 工具，通道④内嵌）。
 *
 * <p>复用 DaTaskBoard 的状态查询面（R10 碰撞裁决），补 list 能力。
 * action=list 列出当前会话的委托任务和 workflow_run 运行；action=status 查看指定任务
 * （{@code task-N}）或运行（{@code wf-…}）的详情。只看当前会话。运行带成员摘要（状态、工具调用数、最近的工具、
 * 收到的消息数），委托任务带执行体摘要；list 另列出最近的 send_message 消息及其投递情况。</p>
 *
 * @since 0.1.3
 */
public final class WorkflowStatusTool extends Tool {
    /** 工具 id。 */
    public static final String TOOL_ID = "workflow_status";

    private final DaTaskBoard board;

    private final RunTranscripts transcripts;

    private final SendMessageTool messages;

    /**
     * 构造工具（只查委托任务）。
     *
     * @param board 委托任务板（与 delegate_task/task_output 共享）
     */
    public WorkflowStatusTool(final DaTaskBoard board) {
        this(board, null);
    }

    /**
     * 构造工具。
     *
     * @param board 委托任务板（与 delegate_task/task_output 共享）
     * @param transcripts workflow_run 的运行记录（null 表示不查运行）
     */
    public WorkflowStatusTool(final DaTaskBoard board, final RunTranscripts transcripts) {
        this(board, transcripts, null);
    }

    /**
     * 构造工具（带消息投递情况）。
     *
     * @param board 委托任务板（与 delegate_task/task_output 共享）
     * @param transcripts workflow_run 的运行记录（null 表示不查运行）
     * @param messages send_message 的消息区（null 表示不列消息）
     */
    public WorkflowStatusTool(final DaTaskBoard board, final RunTranscripts transcripts,
            final SendMessageTool messages) {
        super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                .description("Query background work in this session. action=list shows delegated tasks, "
                        + "workflow runs (with member status) and recent send_message messages (who has taken "
                        + "each one); action=status with task_id (task-N from delegate_task, or a workflow_id "
                        + "from workflow_run) shows details for one of them.")
                .inputParams(Map.of("type", "object",
                        "properties", Map.of(
                                "action", Map.of("type", "string", "enum", List.of("list", "status"),
                                        "description", "list or status"),
                                "task_id", Map.of("type", "string",
                                        "description", "Task ID or workflow_id (required for action=status)")),
                        "required", List.of("action")))
                .build());
        this.board = board;
        this.transcripts = transcripts;
        this.messages = messages;
    }

    @Override
    public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
        String action = args.get("action") instanceof String s ? s : "";
        if (action.isBlank()) {
            return ToolOutput.builder().success(false).error("action is required (list|status)").build();
        }
        if ("list".equals(action)) {
            List<Map<String, Object>> tasks = new ArrayList<>();
            for (String taskId : board.listAll()) {
                Optional<Map<String, Object>> statusOpt = board.statusOf(taskId);
                if (statusOpt.isPresent()) {
                    Map<String, Object> status = new LinkedHashMap<>(statusOpt.orElseThrow());
                    status.put("task_id", taskId);
                    tasks.add(status);
                }
            }
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("tasks", tasks);
            if (transcripts != null) {
                List<Map<String, Object>> workflows = new ArrayList<>();
                for (RunTranscripts.Run run : transcripts.runsOf(DaOrchestrationScope.currentKey())) {
                    workflows.add(runSummary(run));
                }
                data.put("workflows", workflows);
            }
            if (messages != null) {
                data.put("messages", messages.receipts());
            }
            return ToolOutput.builder().success(true).data(data).build();
        }
        if ("status".equals(action)) {
            String taskId = firstText(args, "task_id", "workflow_id", "workflowId");
            if (taskId.isBlank()) {
                return ToolOutput.builder().success(false)
                        .error("task_id is required for action=status").build();
            }
            Optional<Map<String, Object>> statusOpt = board.statusOf(taskId);
            if (statusOpt.isEmpty() && transcripts != null) {
                statusOpt = transcripts.find(DaOrchestrationScope.currentKey(), taskId)
                        .map(WorkflowStatusTool::runSummary);
            }
            if (statusOpt.isEmpty()) {
                return ToolOutput.builder().success(false)
                        .error("unknown task_id: " + taskId).build();
            }
            return ToolOutput.builder().success(true).data(statusOpt.orElseThrow()).build();
        }
        return ToolOutput.builder().success(false)
                .error("unknown action: " + action + " (list|status)").build();
    }

    @Override
    public Iterator<Object> stream(final Map<String, Object> args, final Map<String, Object> kwargs) {
        return List.of(invoke(args, kwargs)).iterator();
    }

    private static Map<String, Object> runSummary(final RunTranscripts.Run run) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("workflow_id", run.workflowId());
        summary.put("status", run.status());
        summary.put("question", run.question());
        summary.put("steps", run.steps());
        run.forest().roots().stream().findFirst()
                .ifPresent(root -> summary.put("root_branch_id", run.qualify(root.branchId())));
        List<Map<String, Object>> members = new ArrayList<>();
        for (MemberActivity activity : run.activities()) {
            members.add(activity.summary());
        }
        if (!members.isEmpty()) {
            summary.put("members", members);
        }
        return summary;
    }

    private static String firstText(final Map<String, Object> args, final String... keys) {
        for (String key : keys) {
            if (args.get(key) instanceof String s && !s.isBlank()) {
                return s;
            }
        }
        return "";
    }
}
