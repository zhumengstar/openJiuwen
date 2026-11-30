/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * delegate_task / task_output 契约测试——提交即返回、轮询到终态、失败带 error。
 */
class DaTaskBoardToolTest {
    /**
     * 工具 invoke 返回值转 ToolOutput 信封（类型不符抛 AssertionError）。
     *
     * @param raw 工具 invoke 返回值
     * @return ToolOutput 信封（类型不符抛 AssertionError）
     */
    private static ToolOutput asToolOutput(final Object raw) {
        if (raw instanceof ToolOutput output) {
            return output;
        }
        throw new AssertionError("expected ToolOutput but was: " + raw.getClass());
    }

    private static ToolOutput pollUntilDone(final TaskOutputTool tool, final String taskId,
            final long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        ToolOutput status = null;
        while (System.currentTimeMillis() < deadline) {
            status = asToolOutput(tool.invoke(Map.of("task_id", taskId), Map.of()));
            if (!"running".equals(((Map<?, ?>) status.getData()).get("status"))) {
                return status;
            }
            Thread.sleep(50);
        }
        return status;
    }

    @Test
    void delegateAndPollUntilCompleted() throws InterruptedException {
        try (DaTaskBoard board = new DaTaskBoard(1)) {
            DelegateTaskTool delegate = new DelegateTaskTool(board, goal -> "done:" + goal);
            TaskOutputTool output = new TaskOutputTool(board);

            ToolOutput submitted = asToolOutput(delegate.invoke(Map.of("goal", "分析X"), Map.of()));
            assertThat(((Map<?, ?>) submitted.getData()).get("status")).isEqualTo("submitted");
            String taskId = String.valueOf(((Map<?, ?>) submitted.getData()).get("task_id"));

            ToolOutput status = pollUntilDone(output, taskId, 5000);
            assertThat(((Map<?, ?>) status.getData()).get("status")).isEqualTo("completed");
            assertThat(String.valueOf(((Map<?, ?>) status.getData()).get("output"))).isEqualTo("done:分析X");
        }
    }

    @Test
    void failingDelegateReportsFailedWithError() throws InterruptedException {
        try (DaTaskBoard board = new DaTaskBoard(1)) {
            DelegateTaskTool delegate =
                    new DelegateTaskTool(board, goal -> {
                        throw new IllegalStateException("boom");
                    });
            TaskOutputTool output = new TaskOutputTool(board);

            ToolOutput submitted = asToolOutput(delegate.invoke(Map.of("goal", "g"), Map.of()));
            String taskId = String.valueOf(((Map<?, ?>) submitted.getData()).get("task_id"));

            ToolOutput status = pollUntilDone(output, taskId, 5000);
            assertThat(((Map<?, ?>) status.getData()).get("status")).isEqualTo("failed");
            assertThat(status.getError()).contains("boom");
        }
    }

    @Test
    void unknownTaskIdReturnsError() {
        TaskOutputTool output = new TaskOutputTool(new DaTaskBoard(1));

        ToolOutput result = asToolOutput(output.invoke(Map.of("task_id", "task-999"), Map.of()));

        assertThat(result.getError()).contains("unknown task_id");
    }

    @Test
    void blankGoalIsRejected() {
        DelegateTaskTool delegate = new DelegateTaskTool(new DaTaskBoard(1), goal -> "x");

        ToolOutput result = asToolOutput(delegate.invoke(Map.of("goal", " "), Map.of()));

        assertThat(result.getError()).isEqualTo("goal is required");
    }
}
