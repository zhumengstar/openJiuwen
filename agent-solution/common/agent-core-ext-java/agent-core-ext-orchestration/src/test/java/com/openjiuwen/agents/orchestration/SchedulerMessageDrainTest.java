/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor;
import com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest;

import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * S-1 审计修法行为测试——send_message drain 消费者在调度器投影中接线。
 *
 * <p>xuefanfan 范式：✅推荐=调度器构造带 messageDrain 函数，投影时自动拼入
 * [pending messages] 段；❌不推荐=消息写入后无人读（原版 DA 同病）。</p>
 *
 * <p>判据：消息写入→投影时拼入→成员执行→drain 后消息清空（取走即清）。</p>
 */
class SchedulerMessageDrainTest {
    @Test
    void messageIsAppendedToSubGoalAndDrained() {
        List<String> writerGoals = Collections.synchronizedList(new java.util.ArrayList<>());
        Map<String, List<String>> pendingMessages = new ConcurrentHashMap<>();
        pendingMessages.put("writer", new CopyOnWriteArrayList<>(List.of("from searcher: focus on section 2")));

        SubAgentExecutor recordingExecutor = (userInput, subGoal) -> {
            if (subGoal.contains("写作")) {
                writerGoals.add(subGoal);
            }
            return "done";
        };

        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: msg-pipeline
                  type: pipeline
                  members:
                    - {id: searcher, instruction: 检索}
                    - {id: writer, instruction: 写作}
                  steps:
                    - {id: s1, member: searcher}
                    - {id: s2, member: writer}
                """);

        try (BlueprintScheduler scheduler = new BlueprintScheduler(new TraceForest(), 1,
                memberId -> {
                    List<String> messages = pendingMessages.get(memberId);
                    if (messages == null || messages.isEmpty()) {
                        return List.of();
                    }
                    // 取走即清
                    List<String> drained = List.copyOf(messages);
                    messages.clear();
                    return drained;
                })) {
            scheduler.execute(spec,
                    Map.of("searcher", recordingExecutor, "writer", recordingExecutor), "user-input");
        }

        assertThat(writerGoals).hasSize(1);
        assertThat(writerGoals.get(0)).as("消息拼入 writer 的 subGoal")
                .contains("[pending messages]").contains("focus on section 2");
        assertThat(writerGoals.get(0)).as("上游产物也在（双通道并存）")
                .contains("[upstream outputs]");
        assertThat(pendingMessages.get("writer")).as("drain 后消息清空").isEmpty();
    }

    @Test
    void messagesAreTakenWhenTheStepStartsNotWhenItIsQueued() {
        // 并发 1：同层的 b 排队等 a 跑完；a 运行期间发给 b 的消息，b 真正开始执行时取走（原来提交时就取，b 收不到）
        Map<String, List<String>> pendingMessages = new ConcurrentHashMap<>();
        pendingMessages.put("b", new CopyOnWriteArrayList<>());
        List<String> goalsOfB = Collections.synchronizedList(new java.util.ArrayList<>());
        SubAgentExecutor first = (userInput, subGoal) -> {
            pendingMessages.get("b").add("from a: use the 2025 caliber");
            return "a done";
        };
        SubAgentExecutor second = (userInput, subGoal) -> {
            goalsOfB.add(subGoal);
            return "b done";
        };
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: queued-drain
                  type: parallel
                  members:
                    - {id: a, instruction: 甲}
                    - {id: b, instruction: 乙}
                """);

        try (BlueprintScheduler scheduler = new BlueprintScheduler(new TraceForest(), 1, memberId -> {
            List<String> messages = pendingMessages.get(memberId);
            if (messages == null || messages.isEmpty()) {
                return List.of();
            }
            List<String> drained = List.copyOf(messages);
            messages.clear();
            return drained;
        })) {
            scheduler.execute(spec, Map.of("a", first, "b", second), "input");
        }

        assertThat(goalsOfB).hasSize(1);
        assertThat(goalsOfB.get(0)).contains("[pending messages]").contains("use the 2025 caliber");
        assertThat(pendingMessages.get("b")).isEmpty();
    }

    @Test
    void noMessagesMeansNoPendingSection() {
        List<String> goals = Collections.synchronizedList(new java.util.ArrayList<>());
        SubAgentExecutor executor = (userInput, subGoal) -> {
            goals.add(subGoal);
            return "done";
        };

        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: no-msg
                  type: single
                  members: [{id: only, instruction: 直跑}]
                """);

        try (BlueprintScheduler scheduler = new BlueprintScheduler(new TraceForest(), 1,
                memberId -> List.of())) {
            scheduler.execute(spec, Map.of("only", executor), "input");
        }

        assertThat(goals).hasSize(1);
        assertThat(goals.get(0)).as("无消息时不拼 pending 段").doesNotContain("[pending messages]");
    }

    @Test
    void nullDrainMeansNoMessageSupport() {
        List<String> goals = Collections.synchronizedList(new java.util.ArrayList<>());
        SubAgentExecutor executor = (userInput, subGoal) -> {
            goals.add(subGoal);
            return "done";
        };

        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: no-drain
                  type: single
                  members: [{id: only, instruction: 直跑}]
                """);

        try (BlueprintScheduler scheduler = new BlueprintScheduler(new TraceForest(), 1)) {
            scheduler.execute(spec, Map.of("only", executor), "input");
        }

        assertThat(goals).hasSize(1);
        assertThat(goals.get(0)).as("null drain 时行为不变（向后兼容）").doesNotContain("[pending messages]");
    }
}
