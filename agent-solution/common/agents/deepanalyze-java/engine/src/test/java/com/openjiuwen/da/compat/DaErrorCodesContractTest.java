/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.common.exception.StatusCode;

import org.junit.jupiter.api.Test;

/**
 * 结构化错误签名的契约测试：宿主映射签名必须与 core StatusCode 真实模板
 * （181008-181012，getErrmsg 原文）逐字对齐——模板措辞漂移时本测试失败，
 * 杜绝签名静默回落启发式层。
 *
 * @since 0.1.4
 */
class DaErrorCodesContractTest {
    @Test
    void timeoutSignature_isSubstringOfCoreTemplate() {
        // Given / When / Then：181008
        assertThat(StatusCode.MODEL_CALL_TIMEOUT.getErrmsg()).contains("model call timeout at");
    }

    @Test
    void rateLimitSignature_isSubstringOfCoreTemplate() {
        // Given / When / Then：181009
        assertThat(StatusCode.MODEL_CALL_RATE_LIMITED.getErrmsg()).contains("rate limited by provider");
    }

    @Test
    void quotaSignature_isSubstringOfCoreTemplate() {
        // Given / When / Then：181010
        assertThat(StatusCode.MODEL_CALL_QUOTA_EXCEEDED.getErrmsg()).contains("insufficient balance or quota");
    }

    @Test
    void authSignature_isSubstringOfCoreTemplate() {
        // Given / When / Then：181011
        assertThat(StatusCode.MODEL_CALL_AUTH_FAILED.getErrmsg()).contains("authentication failed permanently");
    }

    @Test
    void contextSignature_isSubstringOfCoreTemplate() {
        // Given / When / Then：181012
        assertThat(StatusCode.MODEL_CONTEXT_LENGTH_EXCEEDED.getErrmsg()).contains("prompt or context too long");
    }

    @Test
    void fromMessage_realTemplates_resolveToClassifiedCodes() {
        // Given / When / Then：以真实模板文本为输入，五码逐一命中（全链路契约）
        assertThat(DaErrorCodes.fromMessage(StatusCode.MODEL_CALL_TIMEOUT.getErrmsg()))
                .isEqualTo(DaErrorCodes.TIMEOUT);
        assertThat(DaErrorCodes.fromMessage(StatusCode.MODEL_CALL_RATE_LIMITED.getErrmsg()))
                .isEqualTo(DaErrorCodes.RATE_LIMITED);
        assertThat(DaErrorCodes.fromMessage(StatusCode.MODEL_CALL_QUOTA_EXCEEDED.getErrmsg()))
                .isEqualTo(DaErrorCodes.QUOTA_EXCEEDED);
        assertThat(DaErrorCodes.fromMessage(StatusCode.MODEL_CALL_AUTH_FAILED.getErrmsg()))
                .isEqualTo(DaErrorCodes.AUTH_FAILED);
        assertThat(DaErrorCodes.fromMessage(StatusCode.MODEL_CONTEXT_LENGTH_EXCEEDED.getErrmsg()))
                .isEqualTo(DaErrorCodes.CONTEXT_TOO_LONG);
    }
}
