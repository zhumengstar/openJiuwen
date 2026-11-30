/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common.extensions;

import org.slf4j.Logger;

import java.util.LinkedHashMap;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;

/** Immutable host configuration passed to extensions during initialization. */
public record ExtensionConfig(Map<String, Object> config, Logger logger) {
    public ExtensionConfig {
        config = Collections.unmodifiableMap(new LinkedHashMap<>(config == null ? Map.of() : config));
        Objects.requireNonNull(logger, "logger");
    }
}
