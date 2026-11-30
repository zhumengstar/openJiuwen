/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.travel.hotel.skillhub;

import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import java.util.concurrent.CompletionStage;

/**
 * ReactAgent fixture that exposes a deterministic skill handover failure through the external jar.
 *
 * @since 0.1.2
 */
public final class HandoverFailureReActAgent extends ReActAgent {
    public HandoverFailureReActAgent(AgentCard card) {
        super(card);
    }

    @Override
    public CompletionStage<Boolean> registerSkill(String skillPath) {
        throw new IllegalStateException("Forced skill handover failure for the hotel example profile");
    }
}
