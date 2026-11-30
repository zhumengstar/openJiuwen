/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.e2a;

import com.openjiuwen.swarm.common.ModelConfiguration;
import com.openjiuwen.swarm.common.ModelConfiguration.ModelProfile;

/** Resolves the active model name and its configured context-window size. */
final class ContextWindowResolver {
    private ContextWindowResolver() {
    }

    static ResolvedContext resolve(String requestedModel) {
        ModelProfile profile = selectProfile(requestedModel);
        String model = profile == null ? text(requestedModel) : profile.modelName();
        return new ResolvedContext(model, ModelConfiguration.contextWindowTokens(model));
    }

    private static ModelProfile selectProfile(String requestedModel) {
        String requested = text(requestedModel);
        if (!requested.isBlank()) {
            for (ModelProfile profile : ModelConfiguration.profiles()) {
                if (requested.equals(profile.modelName()) || requested.equals(profile.alias())) {
                    return profile;
                }
            }
        }
        return ModelConfiguration.active().orElse(null);
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    record ResolvedContext(String model, int contextMax) { }
}
