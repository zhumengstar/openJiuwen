/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * SkillDevService external dependencies.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/deps.py}
 * (37 lines). The data-class definition lands 1-to-1 in Java; the
 * SkillDevService body and the dependencies on {@code StateStore} and
 * {@code WorkspaceProvider} are placeholders that the runtime will
 * wire once those record types are ported.
 *
 * @since 0.2.5
 */
public record SkillDevDeps(String modelName,
                            Map<String, Object> modelClientConfig,
                            Supplier<List<?>> mcpToolsFactory,
                            Object sysopConfig,
                            Object stateStore,
                            Object workspaceProvider) {

    /**
     * Compact form used by callers that do not need to inject a custom
     * sysop config. The Python default for {@code sysop_config} is
     * {@code None} (i.e. file operations are forbidden).
     */
    public static SkillDevDeps withoutSysop(String modelName,
                                           Map<String, Object> modelClientConfig,
                                           Supplier<List<?>> mcpToolsFactory,
                                           Object stateStore,
                                           Object workspaceProvider) {
        return new SkillDevDeps(modelName, modelClientConfig, mcpToolsFactory,
                null, stateStore, workspaceProvider);
    }
}
