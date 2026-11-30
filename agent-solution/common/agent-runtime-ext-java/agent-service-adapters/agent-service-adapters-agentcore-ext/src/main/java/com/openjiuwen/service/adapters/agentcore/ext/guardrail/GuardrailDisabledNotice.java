/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.guardrail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

/**
 * States at startup that the tool safety guardrail is off.
 *
 * <p>Off is the documented default, so it is not an error. It still has to be visible: the
 * deployment checklist requires confirming the switch from the startup log, and without this line
 * an environment that forgot to turn the guardrail on looks exactly like one that never needed it.</p>
 *
 * @since 0.1.1
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "openjiuwen.service.guardrail", name = "enabled", havingValue = "false",
        matchIfMissing = true)
public class GuardrailDisabledNotice {
    private static final Logger LOGGER = LoggerFactory.getLogger(GuardrailDisabledNotice.class);

    /**
     * Logs the notice once, when the application context is built.
     *
     * @since 0.1.1
     */
    public GuardrailDisabledNotice() {
        LOGGER.info("Tool guardrail disabled: openjiuwen.service.guardrail.enabled is not true, "
                + "tool calls are not permission-checked");
    }
}
