/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.multiagent.model.MultiAgentReasonCode;

import org.junit.jupiter.api.Test;

/**
 * Failure-surface formatting (D11): the detail substituted into the message template is
 * regex-escaped so diagnostics containing {@code $} or {@code \} cannot corrupt the template or
 * raise a replacement error, preserving the distinguishable {@code reason_code} surface.
 *
 * @since 0.1.1
 */
class MultiAgentReasonCodeTest {
    @Test
    void formatQuotesRegexMetaCharactersInDetail() {
        assertThat(MultiAgentReasonCode.MULTI_AGENT_TARGET_MEMBER_NOT_FOUND.format("a$b\\c"))
                .isEqualTo("Target member not found: a$b\\c");
    }

    @Test
    void formatSurvivesLambdaClassNamesWithDollarSigns() {
        // a lambda class name like Foo$$Lambda$123/0x... would be an illegal replacement string
        assertThat(MultiAgentReasonCode.MULTI_AGENT_GROUP_EXECUTE_ERROR
                .format("exploded in Foo$$Lambda$123/0x0000000800b2e000"))
                .contains("Foo$$Lambda$123/0x0000000800b2e000");
    }

    @Test
    void buildErrorKeepsReasonCodeParamsForMetaCharacterDetails() {
        com.openjiuwen.core.common.exception.BaseError error = MultiAgentReasonCode
                .MULTI_AGENT_GROUP_EXECUTE_ERROR.buildError("back\\slash$dollar");
        assertThat(error.getParams().get("reason_code"))
                .isEqualTo(MultiAgentReasonCode.MULTI_AGENT_GROUP_EXECUTE_ERROR.name());
        assertThat(error.getMessage()).contains("back\\slash$dollar");
    }
}
