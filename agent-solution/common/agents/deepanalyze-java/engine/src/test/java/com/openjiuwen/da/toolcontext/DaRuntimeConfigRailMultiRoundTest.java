/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;
import com.openjiuwen.da.compat.DaRuntimeConfig;
import com.openjiuwen.da.handler.DaRuntimeConfigRegistry;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 回归：task-loop 多轮触发时 beforeInvoke 每轮均能读到 runtimeConfig 快照；
 * uninit（Agent 销毁）时注册表条目被清除（凭据不驻留）。
 *
 * @since 0.1.4
 */
class DaRuntimeConfigRailMultiRoundTest {
    private static final String CONV_ID = "conv-multi-round-test";

    @AfterEach
    void cleanup() {
        DaRuntimeConfigRegistry.unregister(CONV_ID);
    }

    @Test
    void beforeInvoke_multiRound_snapshotAvailableInBothRounds() {
        DaRuntimeConfig config = new DaRuntimeConfig(1, null, CONV_ID, null, List.of(), null);
        DaRuntimeConfigRegistry.register(CONV_ID, config);
        DaRuntimeConfigRail rail = new DaRuntimeConfigRail();

        // Round 1
        Map<String, Object> extra1 = new LinkedHashMap<>();
        rail.beforeInvoke(mockCtx(extra1));
        assertThat(extra1).containsKey(DaRuntimeConfigRail.EXTRA_KEY);

        // Round 2：不调 afterInvoke，直接进入下一轮（task-loop 实际行为）
        Map<String, Object> extra2 = new LinkedHashMap<>();
        rail.beforeInvoke(mockCtx(extra2));
        assertThat(extra2)
                .withFailMessage("round 2 must see the snapshot; afterInvoke must not clear the registry mid-task")
                .containsKey(DaRuntimeConfigRail.EXTRA_KEY);
    }

    @Test
    void uninit_clearsRegistry_credentialsNotRetained() {
        DaRuntimeConfig config = new DaRuntimeConfig(1, null, CONV_ID, null, List.of(), null);
        DaRuntimeConfigRegistry.register(CONV_ID, config);
        DaRuntimeConfigRail rail = new DaRuntimeConfigRail();
        rail.beforeInvoke(mockCtx(new LinkedHashMap<>()));

        // Agent 销毁（uninit）：注册表条目必须被清除
        BaseAgent agent = mock(BaseAgent.class);
        rail.uninit(agent);

        assertThat(DaRuntimeConfigRegistry.resolve(CONV_ID))
                .withFailMessage("uninit must unregister the snapshot so credentials are not retained")
                .isEmpty();
    }

    private AgentCallbackContext mockCtx(Map<String, Object> extra) {
        InvokeInputs inputs = mock(InvokeInputs.class);
        when(inputs.getConversationId()).thenReturn(CONV_ID);

        AgentCallbackContext ctx = mock(AgentCallbackContext.class);
        when(ctx.getInputs()).thenReturn(inputs);
        when(ctx.getExtra()).thenReturn(extra);
        when(ctx.getAgent()).thenReturn(null);
        return ctx;
    }
}
