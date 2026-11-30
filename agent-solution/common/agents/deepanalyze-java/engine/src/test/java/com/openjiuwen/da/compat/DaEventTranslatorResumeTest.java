/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static com.openjiuwen.da.compat.DaChunkFixtures.answer;
import static com.openjiuwen.da.compat.DaChunkFixtures.chunk;
import static com.openjiuwen.da.compat.DaChunkFixtures.dataOf;
import static com.openjiuwen.da.compat.DaChunkFixtures.toolPayload;
import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.reactrails.toolkit.ToolCallIdLedger;
import com.openjiuwen.da.testsupport.ToolResults;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 权限确认续跑时工具事件 id 不错位、续跑最终回答补成正文、事件里遮住口令。
 *
 * @since 0.1.3
 */
class DaEventTranslatorResumeTest {
    @Test
    void resumedRun_reEmittedCall_notAnnouncedAgainAndResultKeepsId() {
        // Given：首跑发出 write_file 调用后中断待确认；续跑沿用同一编号簿
        ToolCallIdLedger ledger = new ToolCallIdLedger();
        DaEventTranslator first = new DaEventTranslator("t1", "general", ledger);
        List<DaEvent> announced = first.onChunk(chunk("tool_call", toolPayload("write_file", "call_a", null)));
        String originalId = String.valueOf(dataOf(announced.get(announced.size() - 1)).get("id"));
        DaEventTranslator resumed = new DaEventTranslator("t1", "general", ledger);

        // When：core 续跑时重发同一调用，再给出结果，随后发出第二个调用
        List<DaEvent> reEmitted = resumed.onChunk(chunk("tool_call", toolPayload("write_file", "call_a", null)));
        List<DaEvent> result = resumed.onChunk(chunk("tool_result", toolPayload("write_file", "call_a", "ok")));
        List<DaEvent> second = resumed.onChunk(chunk("tool_call", toolPayload("write_file", "call_b", null)));

        // Then：重发不再产出 tool_call；结果配回原 id；第二个调用接着编号、不与第一个撞号
        assertThat(reEmitted).noneMatch(event -> "tool_call".equals(event.event()));
        assertThat(dataOf(result.get(0)).get("id")).isEqualTo(originalId);
        Object secondId = dataOf(second.get(second.size() - 1)).get("id");
        assertThat(secondId).isEqualTo("t1-tc-0-1-write_file").isNotEqualTo(originalId);
    }

    @Test
    void resumedRun_writeConfirmedBeforeShortAnswer_autoPushesAcrossRuns() {
        // Given：首跑 write_file 待确认中断；续跑重发同一调用并完成写入
        ToolCallIdLedger ledger = new ToolCallIdLedger();
        Map<String, Object> call = reportWrite();
        new DaEventTranslator("t1", "general", ledger).onChunk(chunk("tool_call", call));
        DaEventTranslator resumed = new DaEventTranslator("t1", "general", ledger);
        resumed.onChunk(chunk("tool_call", call));
        resumed.onChunk(chunk("tool_result", reportWritten(call)));

        // When：续跑后只答一句；Then：补推写入的报告
        List<DaEvent> events = new DaEventTranslator("t1", "general", ledger).onChunk(answer("已写入 output/r.md。"));
        assertThat(events).extracting(DaEvent::event).contains("push_content");
    }

    @Test
    void streamingResume_noReEmittedCall_autoPushesAndSummarizesCall() {
        // Given：首跑 write_file 待确认中断；续跑段不再重发调用，只来结果
        ToolCallIdLedger ledger = new ToolCallIdLedger();
        Map<String, Object> call = reportWrite();
        new DaEventTranslator("t1", "general", ledger).onChunk(chunk("tool_call", call));
        DaEventTranslator resumed = new DaEventTranslator("t1", "general", ledger);
        List<DaEvent> resultEvents = resumed.onChunk(chunk("tool_result", reportWritten(call)));

        // When：续跑后只答一句
        List<DaEvent> events = resumed.onChunk(answer("已写入 output/r.md。"));

        // Then：结果配回首跑的 id；补推写入的报告；complete 汇总里有这次调用（带入参、已完成）
        assertThat(dataOf(resultEvents.get(resultEvents.size() - 1)).get("id")).isEqualTo("t1-tc-0-0-write_file");
        assertThat(events).extracting(DaEvent::event).contains("push_content");
        DaEvent complete = events.stream().filter(event -> "complete".equals(event.event())).findFirst().orElseThrow();
        List<?> calls = ToolResults.list(dataOf(complete).get("toolCalls"));
        assertThat(calls).hasSize(1);
        Map<String, Object> summarized = ToolResults.map(calls.get(0));
        assertThat(summarized.get("status")).isEqualTo("completed");
        assertThat(ToolResults.map(summarized.get("input")).get("path")).isEqualTo("output/r.md");
    }

    @Test
    void finishedCall_isNotTakenBackByLaterRun() {
        // Given：首跑里调用与结果都到了
        ToolCallIdLedger ledger = new ToolCallIdLedger();
        DaEventTranslator first = new DaEventTranslator("t1", "general", ledger);
        first.onChunk(chunk("tool_call", toolPayload("read_file", "call_r", null)));
        first.onChunk(chunk("tool_result", toolPayload("read_file", "call_r", "ok")));

        // Then：编号簿里不再挂着它
        assertThat(ledger.takePending("call_r")).isEmpty();
    }

    @Test
    void resumedRun_answerWithoutStreamedText_isEmittedAsContent() {
        ToolCallIdLedger ledger = new ToolCallIdLedger();
        new DaEventTranslator("t1", "general", ledger);
        DaEventTranslator resumed = new DaEventTranslator("t1", "general", ledger);
        List<DaEvent> events = resumed.onChunk(answer("最终回答"));
        assertThat(events).extracting(DaEvent::event).containsSubsequence("content_start", "content_delta",
                "content_end", "complete", "done");
    }

    @Test
    void firstRun_answerWithoutStreamedText_isNotDuplicatedAsContent() {
        DaEventTranslator translator = new DaEventTranslator("t1", "general", new ToolCallIdLedger());
        List<DaEvent> events = translator.onChunk(answer("最终回答"));
        assertThat(events).extracting(DaEvent::event).doesNotContain("content_delta");
    }

    @Test
    void toolCallInput_secretArgsAreMasked() {
        DaEventTranslator translator = new DaEventTranslator("t1", "general", new ToolCallIdLedger());
        Map<String, Object> payload = toolPayload("db_connect", "call_c", null);
        payload.put("tool_args", Map.of("host", "da-postgres", "password", "s3cret"));
        List<DaEvent> events = translator.onChunk(chunk("tool_call", payload));
        Map<String, Object> input = ToolResults.map(dataOf(events.get(events.size() - 1)).get("input"));
        assertThat(input.get("password")).isEqualTo("***");
        assertThat(input.get("host")).isEqualTo("da-postgres");
    }

    // 写一份长报告的 write_file 调用
    private static Map<String, Object> reportWrite() {
        Map<String, Object> call = toolPayload("write_file", "call_w", null);
        call.put("tool_args", Map.of("path", "output/r.md", "content", "报告正文".repeat(200)));
        return call;
    }

    private static Map<String, Object> reportWritten(Map<String, Object> call) {
        Map<String, Object> result = new LinkedHashMap<>(call);
        result.put("tool_result", "{\"chars\":800,\"path\":\"output/r.md\"}");
        return result;
    }
}
