/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.fast;

import com.openjiuwen.agents.intent.model.InvokeToolAction;

/** One-use directive with identity-bound invocation evidence. Never serialized to a model. */
record FastIntentDirective(String directiveId, long catalogVersion, String intentId, InvokeToolAction action,
        FastIntentInvocationState invocation) {
    @Override
    public String toString() {
        return "FastIntentDirective[internal]";
    }
}
