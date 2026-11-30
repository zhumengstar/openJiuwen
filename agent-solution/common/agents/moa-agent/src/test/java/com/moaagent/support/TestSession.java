/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.support;

import com.openjiuwen.core.session.AgentSessionApi;

import java.util.Collections;
import java.util.Iterator;

/**
 * In-memory test sessions without a runtime stream.
 *
 * @since 0.1.0
 */
public interface TestSession extends AgentSessionApi {
    @Override
    default void writeStream(Object data) { }

    @Override
    default Iterator<Object> streamIterator() {
        return Collections.emptyIterator();
    }
}
