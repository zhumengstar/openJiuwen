/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * MemberEventGate：起止事件必过；工具调用按成员、按运行、按秒限量，结果与调用成对；丢弃数记进结束事件。
 */
class MemberEventGateTest {
    @Test
    void capsToolCallsPerMemberKeepsPairsAndReportsSuppressed() {
        List<Map<String, Object>> passed = new ArrayList<>();
        AtomicLong clock = new AtomicLong();
        MemberEventGate gate = new MemberEventGate((a, kind, payload) -> passed.add(payload), clock::get);
        MemberActivity activity = new MemberActivity("s1", "m", "", gate);

        activity.begin("in", List.of());
        for (int i = 0; i < MemberEventGate.TOOL_CALLS_PER_MEMBER + 5; i++) {
            clock.addAndGet(1000L);
            activity.toolStarted("c" + i, "grep", "{}");
            activity.toolFinished("c" + i, "grep", false, "ok");
        }
        activity.finish("done");

        long calls = passed.stream().filter(payload -> payload.containsKey("input")).count();
        long results = passed.stream().filter(payload -> payload.containsKey("output")).count();
        assertThat(calls).isEqualTo(MemberEventGate.TOOL_CALLS_PER_MEMBER);
        assertThat(results).isEqualTo(calls);
        Map<String, Object> end = passed.get(passed.size() - 1);
        assertThat(end).containsEntry("status", "completed").containsEntry("suppressedEvents", 10)
                .containsEntry("toolCallCount", MemberEventGate.TOOL_CALLS_PER_MEMBER + 5);
        assertThat(activity.snapshot()).as("记录本身不受限流影响")
                .containsEntry("tool_call_count", MemberEventGate.TOOL_CALLS_PER_MEMBER + 5);
    }

    @Test
    void limitsEventsPerSecondAcrossMembers() {
        List<MemberActivity.Kind> passed = new ArrayList<>();
        AtomicLong clock = new AtomicLong();
        MemberEventGate gate = new MemberEventGate((a, kind, payload) -> passed.add(kind), clock::get);
        MemberActivity first = new MemberActivity("s1", "a", "", gate);
        MemberActivity second = new MemberActivity("s2", "b", "", gate);

        first.begin("in", List.of());
        second.begin("in", List.of());
        for (int i = 0; i < 8; i++) {
            first.toolStarted("a" + i, "grep", "{}");
            second.toolStarted("b" + i, "grep", "{}");
        }
        clock.addAndGet(1000L);
        first.modelResponded("next second");

        assertThat(passed.stream().filter(kind -> kind == MemberActivity.Kind.TOOL_CALL).count())
                .isEqualTo(MemberEventGate.EVENTS_PER_SECOND);
        assertThat(passed).contains(MemberActivity.Kind.CHUNK);
        assertThat(passed.stream().filter(kind -> kind == MemberActivity.Kind.START).count()).isEqualTo(2);
    }

    @Test
    void capsChunksPerMemberAndEventsPerRun() {
        List<MemberActivity.Kind> passed = new ArrayList<>();
        AtomicLong clock = new AtomicLong();
        MemberEventGate gate = new MemberEventGate((a, kind, payload) -> passed.add(kind), clock::get);
        MemberActivity chatty = new MemberActivity("s1", "chatty", "", gate);
        chatty.begin("in", List.of());
        for (int i = 0; i < MemberEventGate.CHUNKS_PER_MEMBER + 3; i++) {
            clock.addAndGet(1000L);
            chatty.modelResponded("turn " + i);
        }
        int members = MemberEventGate.EVENTS_PER_RUN / MemberEventGate.TOOL_CALLS_PER_MEMBER + 2;
        for (int m = 0; m < members; m++) {
            MemberActivity member = new MemberActivity("m" + m, "m" + m, "", gate);
            member.begin("in", List.of());
            for (int i = 0; i < MemberEventGate.TOOL_CALLS_PER_MEMBER; i++) {
                clock.addAndGet(1000L);
                member.toolStarted("c" + i, "grep", "{}");
            }
            member.finish("done");
        }

        assertThat(passed.stream().filter(kind -> kind == MemberActivity.Kind.CHUNK).count())
                .isEqualTo(MemberEventGate.CHUNKS_PER_MEMBER);
        assertThat(passed.stream().filter(kind -> kind == MemberActivity.Kind.TOOL_CALL
                || kind == MemberActivity.Kind.CHUNK).count()).isEqualTo(MemberEventGate.EVENTS_PER_RUN);
        assertThat(passed.stream().filter(kind -> kind == MemberActivity.Kind.COMPLETE).count())
                .as("结束事件不受限").isEqualTo(members);
    }
}
