/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.continuation;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Local domain routing and a request-chain limit independent of model iterations. */
@ConfigurationProperties(prefix = "moa.intent-switch")
public record IntentSwitchPolicy(@DefaultValue("5") int maxSwitches) {
    public IntentSwitchPolicy {
        if (maxSwitches < 1 || maxSwitches > 100) {
            throw new IllegalArgumentException("意图切换上限必须在 1 到 100 之间");
        }
    }

    /**
     * Creates the framework default policy.
     *
     * @return default policy
     */
    public static IntentSwitchPolicy defaults() {
        return new IntentSwitchPolicy(5);
    }
}
