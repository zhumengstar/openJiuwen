/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.tools.spi;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.edp.config.EdpConfig;

/**
 * Trusted in-process Java tool extension, discovered using ServiceLoader.
 * Implementations must be thread-safe and return a fresh Tool and ToolCard per build.
 * Register the implementation in META-INF/services/com.openjiuwen.edp.tools.spi.EdpaToolProvider.
 *
 * @since 2026-09-08
 */
public interface EdpaToolProvider {
    /**
     * Returns the stable tool name used by configuration.
     *
     * @return provider tool name
     */
    String toolName();

    /**
     * Builds a fresh tool instance.
     *
     * @param edpConfig EDP configuration
     * @return new tool instance
     */
    Tool build(EdpConfig edpConfig);
}
