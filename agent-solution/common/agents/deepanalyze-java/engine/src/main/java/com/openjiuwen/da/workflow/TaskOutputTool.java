/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * task_output 工具——查询委托任务进度与产物（1030 §二.7 三件套第三件）。
 *
 * <p>入参 {@code task_id}；出参：running（无 output）/ completed（带 output）/
 * failed（带 error）/ 未知 id 走 error 文案。</p>
 *
 * @since 0.1.3
 */
public final class TaskOutputTool extends Tool {
    /** 工具 id。 */
    public static final String TOOL_ID = "task_output";

    private final DaTaskBoard board;

    /**
     * 构造工具。
     *
     * @param board 任务板（共享单例）
     */
    public TaskOutputTool(final DaTaskBoard board) {
        super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                .description("Query the progress and output of a delegated task. Input the task_id returned "
                        + "by delegate_task; returns running/completed/failed with output when available.")
                .inputParams(Map.of("type", "object",
                        "properties", Map.of("task_id",
                                Map.of("type", "string", "description", "Task id from delegate_task")),
                        "required", List.of("task_id")))
                .build());
        this.board = board;
    }

    @Override
    public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
        String taskId = args.get("task_id") instanceof String s ? s : "";
        if (taskId.isBlank()) {
            return ToolOutput.builder().success(false).error("task_id is required").build();
        }
        Optional<Map<String, Object>> statusOpt = board.statusOf(taskId);
        if (statusOpt.isEmpty()) {
            return ToolOutput.builder().success(false).error("unknown task_id: " + taskId).build();
        }
        Map<String, Object> status = statusOpt.orElseThrow();
        boolean failed = "failed".equals(status.get("status"));
        return ToolOutput.builder().success(!failed).data(status)
                .error(failed ? String.valueOf(status.get("error")) : null)
                .build();
    }

    @Override
    public Iterator<Object> stream(final Map<String, Object> args, final Map<String, Object> kwargs) {
        return List.of(invoke(args, kwargs)).iterator();
    }
}
