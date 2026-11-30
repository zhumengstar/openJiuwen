/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agents.orchestration.BlueprintException;
import com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor;
import com.openjiuwen.da.workflow.DaWorkflowRunner;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 工作流事件面白盒验收——经总线通配观测缝锁定「workflow_start 已发则
 * workflow_complete 必发」的三条路径（成功 / catch 面内失败 / finally 面外兜底）
 * 与止事件的真实耗时字段。
 *
 * <p>订阅键运行期生成且不可预知、总线无保留无通配主路订阅，黑盒无法观测
 * 本次运行的起止事件；本类经 {@link DaPushEventBus#subscribeAll} 旁路取证，
 * 与工具出参的键外流断言互补（后者证明键可得，本类证明事件必达）。</p>
 */
class DaWorkflowRunnerEventTest {
    private static final String SINGLE_BLUEPRINT = """
            blueprint:
              id: evt-single
              type: single
              members: [{id: only, instruction: 直跑}]
            """;

    /**
     * 成功路径：起止事件成对、同键、completed 且带非负真实耗时。
     */
    @Test
    void successPathEmitsStartAndCompleteWithRealDuration() {
        DaWorkflowRunner runner = new DaWorkflowRunner(
                member -> (SubAgentExecutor) (userInput, subGoal) -> "ok", 1);
        List<DaEvent> events = new CopyOnWriteArrayList<>();
        DaPushEventBus.Unsubscribe handle = DaPushEventBus.getInstance().subscribeAll(events::add);
        try {
            runner.run(SINGLE_BLUEPRINT, "q");
        } finally {
            handle.unsubscribe();
        }

        assertThat(events).extracting(DaEvent::event)
                .containsExactly("workflow_start", "workflow_complete");
        Map<?, ?> complete = payload(events.get(1));
        assertThat(complete.get("status")).isEqualTo("completed");
        assertThat(complete.get("workflowId")).isEqualTo(payload(events.get(0)).get("workflowId"));
        assertThat(complete.get("totalDuration")).isInstanceOfSatisfying(Long.class,
                millis -> assertThat(millis).isGreaterThanOrEqualTo(0L));
    }

    /**
     * catch 面内失败（成员执行期异常经调度器包装为 BlueprintException）：
     * 补发 failed 止事件，异常原样上抛。
     */
    @Test
    void catchSurfaceFailureEmitsFailedCompleteAndRethrows() {
        DaWorkflowRunner runner = new DaWorkflowRunner(member -> (SubAgentExecutor) (userInput, subGoal) -> {
            throw new IllegalStateException("member boom");
        }, 1);
        List<DaEvent> events = new CopyOnWriteArrayList<>();
        DaPushEventBus.Unsubscribe handle = DaPushEventBus.getInstance().subscribeAll(events::add);
        try {
            assertThatThrownBy(() -> runner.run(SINGLE_BLUEPRINT, "q"))
                    .isInstanceOf(BlueprintException.class);
        } finally {
            handle.unsubscribe();
        }

        assertStartThenComplete(events, "failed");
    }

    /**
     * catch 面外逃逸（绑定期成员工厂抛非枚举运行时异常）：finally 兜底补发
     * failed 止事件，原异常不吞不换型原样逃逸。
     */
    @Test
    void outsideCatchEscapeEmitsFailedCompleteViaFinally() {
        DaWorkflowRunner runner = new DaWorkflowRunner(member -> {
            throw new UnsupportedOperationException("backend config missing");
        }, 1);
        List<DaEvent> events = new CopyOnWriteArrayList<>();
        DaPushEventBus.Unsubscribe handle = DaPushEventBus.getInstance().subscribeAll(events::add);
        try {
            assertThatThrownBy(() -> runner.run(SINGLE_BLUEPRINT, "q"))
                    .isInstanceOf(UnsupportedOperationException.class)
                    .hasMessageContaining("backend config missing");
        } finally {
            handle.unsubscribe();
        }

        assertStartThenComplete(events, "failed");
    }

    private static void assertStartThenComplete(final List<DaEvent> events, final String expectedStatus) {
        assertThat(events).extracting(DaEvent::event)
                .containsExactly("workflow_start", "workflow_complete");
        Map<?, ?> complete = payload(events.get(1));
        assertThat(complete.get("status")).isEqualTo(expectedStatus);
        assertThat(complete.get("workflowId")).isEqualTo(payload(events.get(0)).get("workflowId"));
    }

    private static Map<?, ?> payload(final DaEvent event) {
        if (event.data() instanceof Map<?, ?> map) {
            return map;
        }
        throw new AssertionError("event payload is not a map: " + event.event());
    }
}
