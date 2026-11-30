/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.spi;

import com.openjiuwen.agents.intent.api.IntentExecutionContext;
import com.openjiuwen.agents.intent.exception.IntentMatchException;
import com.openjiuwen.agents.intent.model.IntentDefinition;

import java.util.List;

/**
 * SPI for returning ordered candidate intents for a single execution context.
 *
 * @since 0.1.0
 */
@FunctionalInterface
public interface IntentMatcher {
    /**
     * Matches the routing semantic against the current catalog snapshot.
     *
     * @param context single-call execution context
     * @return ordered original catalog objects, or an empty list when no intent matches
     * @throws IntentMatchException when matching fails
     */
    List<IntentDefinition> match(IntentExecutionContext context) throws IntentMatchException;
}
