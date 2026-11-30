/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.fast;

import com.openjiuwen.core.foundation.llm.schema.BaseMessage;

import java.util.Map;

/**
 * Request-local control message consumed by the model bridge before provider dispatch.
 */
final class FastIntentDirectiveMessage extends BaseMessage {
    private final FastIntentDirective directive;

    FastIntentDirectiveMessage(FastIntentDirective directive) {
        super("system", "[internal fast intent directive]");
        this.directive = directive;
    }

    FastIntentDirective directive() {
        return directive;
    }

    @Override
    public Map<String, Object> modelDump() {
        throw new IllegalStateException("FAST_INTENT_DIRECTIVE_NOT_CONSUMED");
    }

    @Override
    public String toString() {
        return "[internal fast intent directive]";
    }
}
