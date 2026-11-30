/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static com.openjiuwen.da.compat.DaChunkFixtures.answer;
import static com.openjiuwen.da.compat.DaChunkFixtures.chunk;
import static com.openjiuwen.da.compat.DaChunkFixtures.dataOf;
import static com.openjiuwen.da.compat.DaChunkFixtures.errorChunk;
import static com.openjiuwen.da.compat.DaChunkFixtures.nativeCall;
import static com.openjiuwen.da.compat.DaChunkFixtures.taskLoopResult;
import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.config.DaRunTimeout;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 任务循环没拿到本轮结果时报失败：core 等一轮到点（completion_timeout）后仍写出 deep_agent_result，
 * 最后一轮只有 error 键，不能拆包成 completed、回答为空。
 *
 * @since 0.1.3
 */
class DaEventTranslatorRunAbortTest {
    private static final String TASK_ID = "task-e16";

    // 内存检查点逐出了还在跑的会话时，core 收尾提交在顶层结果之后报的错
    private static final String LATE_COMMIT_ERROR = "post agent execute error, session_id=s1, agent=deepanalyze-agent, "
            + "error=''agent store not found''";

    private final DaEventTranslator translator = new DaEventTranslator(TASK_ID, "general");

    @AfterEach
    void restoreRunTimeout() {
        DaRunTimeout.useSeconds(DaRunTimeout.DEFAULT_SECONDS);
    }

    @Test
    void completionTimeoutRound_reportsFailedWithReadableReason() {
        DaRunTimeout.useSeconds(1800);
        translator.onChunk(chunk("tool_call", nativeCall("call_1", "sleep", "{\"duration\":660}")));
        Map<String, Object> finalRound = new LinkedHashMap<>();
        finalRound.put("error", "completion_timeout");
        finalRound.put("task_id", "round_1");
        finalRound.put("query", "sleep 660");

        List<DaEvent> pending = translator.onChunk(chunk("answer", taskLoopResult(finalRound, null)));
        List<DaEvent> closed = translator.onStreamClosed();

        assertThat(pending).isEmpty();
        assertThat(closed).extracting(DaEvent::event).containsExactly("error", "done");
        Map<String, Object> error = dataOf(closed.get(0));
        assertThat(String.valueOf(error.get("error"))).startsWith("单轮运行超过 30 分钟被中止").contains("completion_timeout");
        assertThat(error.get("code")).isEqualTo(DaErrorCodes.TIMEOUT);
        assertThat(dataOf(closed.get(1)).get("status")).isEqualTo("failed");
        assertThat(translator.getTerminalStatus()).isEqualTo("failed");
        assertThat(translator.getTerminalError()).contains("30 分钟");
    }

    @Test
    void cancelledRoundWithoutUserCancel_reportsFailed() {
        translator.onChunk(chunk("llm_output", Map.of("content", "前半段正文")));
        translator.onChunk(chunk("answer", taskLoopResult(Map.of("error", "cancelled"), null)));

        List<DaEvent> closed = translator.onStreamClosed();

        assertThat(dataOf(closed.get(closed.size() - 1)).get("status")).isEqualTo("failed");
        assertThat(translator.getTerminalError()).isEqualTo("本轮运行没有完成就结束了：cancelled");
    }

    @Test
    void rejectedRunTopLevelError_reportsFailed() {
        translator.onChunk(answer(Map.of("type", "deep_agent_result", "rejected", true, "error", "rejected by rail")));

        List<DaEvent> closed = translator.onStreamClosed();

        assertThat(translator.getTerminalStatus()).isEqualTo("failed");
        assertThat(closed).extracting(DaEvent::event).contains("error");
    }

    @Test
    void completedRound_stillCompletes() {
        Map<String, Object> finalRound = Map.of("status", "completed", "output", "两次等待完成");
        translator.onChunk(chunk("answer", taskLoopResult(finalRound, "两次等待完成")));

        List<DaEvent> closed = translator.onStreamClosed();

        Map<String, Object> done = dataOf(closed.get(closed.size() - 1));
        assertThat(done.get("status")).isEqualTo("completed");
        assertThat(done.get("output")).isEqualTo("两次等待完成");
    }

    @Test
    void frameIntervalTimeout_errorMessageReadable() {
        List<DaEvent> events = translator.onStreamError(new IllegalStateException(
                "stream output next stream chunk timeout, interval_timeout=1860s, error=''"));

        Map<String, Object> error = dataOf(events.get(0));
        assertThat(String.valueOf(error.get("error"))).startsWith("运行中长时间没有新的输出，已中止")
                .contains("interval_timeout=1860s");
        assertThat(error.get("code")).isEqualTo(DaErrorCodes.TIMEOUT);
    }

    @Test
    void completionTimeoutThenLateCommitError_onlyReadableTimeoutSent() {
        DaRunTimeout.useSeconds(1920);
        translator.onChunk(chunk("answer", taskLoopResult(Map.of("error", "completion_timeout"), null)));

        List<DaEvent> failed = translator.onChunk(errorChunk(LATE_COMMIT_ERROR));
        List<DaEvent> afterError = translator.onStreamError(new IllegalStateException(LATE_COMMIT_ERROR));

        assertThat(failed).extracting(DaEvent::event).containsExactly("error", "done");
        Map<String, Object> error = dataOf(failed.get(0));
        assertThat(String.valueOf(error.get("error"))).startsWith("单轮运行超过 32 分钟被中止")
                .doesNotContain("agent store not found");
        assertThat(error.get("code")).isEqualTo(DaErrorCodes.TIMEOUT);
        assertThat(afterError).as("运行时随后的 onError 不再出第二条错误").isEmpty();
        assertThat(translator.isRunAborted()).isTrue();
    }

    @Test
    void completionTimeoutThenStreamErrorOnly_readableTimeout() {
        translator.onChunk(chunk("answer", taskLoopResult(Map.of("error", "completion_timeout"), null)));

        List<DaEvent> failed = translator.onStreamError(new IllegalStateException(LATE_COMMIT_ERROR));

        assertThat(String.valueOf(dataOf(failed.get(0)).get("error"))).contains("completion_timeout")
                .doesNotContain("post agent execute");
    }

    @Test
    void completedAnswerThenLateCommitError_answerStillDelivered() {
        translator.onChunk(chunk("answer", taskLoopResult(Map.of("status", "completed", "output", "分析完成"), "分析完成")));

        List<DaEvent> events = translator.onChunk(errorChunk(LATE_COMMIT_ERROR));

        assertThat(events).extracting(DaEvent::event).contains("complete", "done").doesNotContain("error");
        assertThat(translator.getTerminalStatus()).isEqualTo("completed");
        assertThat(translator.getTerminalOutput()).isEqualTo("分析完成");
        assertThat(translator.isRunAborted()).isFalse();
    }

    @Test
    void completedAnswerThenOtherLateError_stillFails() {
        translator.onChunk(chunk("answer", taskLoopResult(Map.of("status", "completed", "output", "x"), "x")));

        List<DaEvent> events = translator.onStreamError(new IllegalStateException("model call failed"));

        assertThat(translator.getTerminalStatus()).isEqualTo("failed");
        assertThat(String.valueOf(dataOf(events.get(0)).get("error"))).isEqualTo("model call failed");
    }

    @Test
    void interruptRoundThenLateCommitError_failsWithTheError() {
        translator.onChunk(answer(Map.of("type", "deep_agent_result", "result_type", "interrupt",
                "output", Map.of("tool_name", "bash"))));

        translator.onStreamError(new IllegalStateException(LATE_COMMIT_ERROR));

        assertThat(translator.getTerminalStatus()).as("中断没能发出，不能当完成").isEqualTo("failed");
    }
}
