/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.control;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.multiagent.core.MemberMessageType;
import com.openjiuwen.studio.dsl.multiagent.core.Message;
import com.openjiuwen.studio.dsl.multiagent.model.MultiAgentReasonCode;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

/**
 * Post-loop limit-exit decision ({@link HierarchicalControlAgent#maxCallsErrorFrame}),
 * mirroring the Python oracle {@code calls > max_agent_calls and not force_default_workflow}.
 * The suppression is unreachable from a single {@code execute} run (the loop guard exits
 * before a force-default selection can be made), so the decision is unit-tested directly.
 *
 * @since 0.1.1
 */
class HierarchicalControlAgentLimitExitTest {
    @Test
    void suppressedWhenForceDefault() {
        assertThat(HierarchicalControlAgent.maxCallsErrorFrame(3, 2, true)).isEmpty();
    }

    @Test
    void emptyWhenNotOverrun() {
        assertThat(HierarchicalControlAgent.maxCallsErrorFrame(3, 3, false)).isEmpty();
        assertThat(HierarchicalControlAgent.maxCallsErrorFrame(2, 3, false)).isEmpty();
    }

    @Test
    void errorFrameWhenOverrunWithoutForceDefault() {
        Optional<Message> error = HierarchicalControlAgent.maxCallsErrorFrame(3, 2, false);
        assertThat(error).isPresent();
        assertThat(error.get().getType()).isEqualTo(MemberMessageType.ERROR);
        assertThat(error.get().getAgentId()).isEqualTo(HierarchicalControlAgent.CONTROL_AGENT_ID);
        Map<?, ?> payload = (Map<?, ?>) error.get().getData().getData();
        assertThat(payload.get("code")).isEqualTo(
                MultiAgentReasonCode.MULTI_AGENT_GROUP_EXECUTE_ERROR.reasonCode());
        assertThat(String.valueOf(payload.get("message"))).contains("Reached maximum agent calls limit (2)");
    }

    @Test
    void errorFrameWhenOverrunCarriesStableReason() {
        Optional<Message> error = HierarchicalControlAgent.maxCallsErrorFrame(3, 2, false);
        assertThat(error).isPresent();
        Map<?, ?> payload = (Map<?, ?>) error.get().getData().getData();
        assertThat(payload.get("reason")).isEqualTo("MAX_AGENT_CALLS_EXCEEDED");
    }
}
