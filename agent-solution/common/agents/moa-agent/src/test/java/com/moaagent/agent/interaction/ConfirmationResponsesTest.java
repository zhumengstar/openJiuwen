/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.interaction;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

/**
 * 验证确定性的确认词识别，不把非字符串或自由表达作为授权。
 *
 * @since 0.1.0
 */
class ConfirmationResponsesTest {
    @ParameterizedTest
    @ValueSource(strings = {"确认", "确认执行", "确定", "是", "好", "好的", "同意", "ok", "OK", "Ok", "oK",
            "yes", "YES", "YeS", "\t好的\n"})
    void explicitApprovalAliasesAreAccepted(String response) {
        assertThat(ConfirmationResponses.approved(response)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"拒绝", "不好", "不确定", "不是", "未同意", "ok?", "好的但不要执行", "好的，改成200分钟", ""})
    void approvalRequiresWholeReplyMatch(String response) {
        assertThat(ConfirmationResponses.approved(response)).isFalse();
    }

    @Test
    void nonTextResponsesDoNotAuthorize() {
        assertThat(ConfirmationResponses.approved(null)).isFalse();
        assertThat(ConfirmationResponses.approved(true)).isFalse();
        assertThat(ConfirmationResponses.approved(Map.of("approved", true))).isFalse();
    }
}
