/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.fast;

import com.openjiuwen.agents.intent.api.IntentSuite;
import com.openjiuwen.agents.intent.spi.IntentMatcher;
import com.openjiuwen.agents.intent.spi.TaskCountRecognizer;
import com.openjiuwen.core.foundation.llm.Model;

/**
 * Explicit dependencies installed by {@link FastIntentDeepAgentBinder}.
 *
 * @since 0.1.1
 */
public record FastIntentBinding(IntentSuite suite, FastIntentConfig config, Model delegateModel,
        TaskCountRecognizer recognizer, IntentMatcher matcher) {
}
