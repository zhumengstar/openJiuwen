/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.spec.dto.AgentFailureDescriptor;
import com.openjiuwen.service.spec.exception.AgentExecutionException;

import org.junit.jupiter.api.Test;

/**
 * DaErrorCodes 单测：core 分类错误结构化签名（181008-181012）精确命中、
 * 处置文案、特征词映射优先级与兜底；结构化失败码优先于文案。
 *
 * @since 0.1.1
 */
class DaErrorCodesTest {
    @Test
    void fromFailure_structuredBusyDescriptorWinsOverWording() {
        // ext 会话忙守卫的结构化码优先——拒绝文案不含 busy 字样也判 BUSY；
        // 未登记的描述符码与无描述符的异常退回文案映射
        AgentExecutionException busy = new AgentExecutionException(
                "another task is still running for this conversation",
                new AgentFailureDescriptor("CONVERSATION_BUSY", null, true), null);
        assertThat(DaErrorCodes.fromFailure(busy, busy.getMessage())).isEqualTo(DaErrorCodes.BUSY);
        AgentExecutionException other = new AgentExecutionException("model connection refused",
                new AgentFailureDescriptor("UPSTREAM_FAILURE", null, false), null);
        assertThat(DaErrorCodes.fromFailure(other, other.getMessage())).isEqualTo(DaErrorCodes.MODEL_ERROR);
        assertThat(DaErrorCodes.fromFailure(new IllegalStateException("task executor saturated"),
                "task executor saturated")).isEqualTo(DaErrorCodes.BUSY);
        assertThat(DaErrorCodes.fromFailure(null, "something odd")).isEqualTo(DaErrorCodes.INTERNAL);
    }

    @Test
    void fromMessage_featureWordsMapToCodes() {
        // Given / When / Then：五类特征各一例 + 空与未知兜底
        assertThat(DaErrorCodes.fromMessage("connection timed out")).isEqualTo(DaErrorCodes.TIMEOUT);
        assertThat(DaErrorCodes.fromMessage("sessionId is required")).isEqualTo(DaErrorCodes.VALIDATION);
        assertThat(DaErrorCodes.fromMessage("tool execution blew up")).isEqualTo(DaErrorCodes.TOOL_ERROR);
        assertThat(DaErrorCodes.fromMessage("model api key rejected")).isEqualTo(DaErrorCodes.MODEL_ERROR);
        // 拥塞类：会话忙与池饱和归 ENGINE_BUSY
        assertThat(DaErrorCodes.fromMessage("Conversation busy: another task is still running"))
                .isEqualTo(DaErrorCodes.BUSY);
        assertThat(DaErrorCodes.fromMessage("task executor saturated")).isEqualTo(DaErrorCodes.BUSY);
        assertThat(DaErrorCodes.fromMessage("something odd")).isEqualTo(DaErrorCodes.INTERNAL);
        assertThat(DaErrorCodes.fromMessage(null)).isEqualTo(DaErrorCodes.INTERNAL);
        assertThat(DaErrorCodes.fromMessage("")).isEqualTo(DaErrorCodes.INTERNAL);
    }

    @Test
    void fromMessage_structuredSignatures_mapToClassifiedCodes() {
        // Given / When / Then：core 分类错误（181008-181012）模板签名逐码命中
        assertThat(DaErrorCodes.fromMessage(
                "BaseError: model call timeout at connect, effective timeout 10s, reason: x"))
                .isEqualTo(DaErrorCodes.TIMEOUT);
        assertThat(DaErrorCodes.fromMessage(
                "BaseError: model call timeout at stream idle, effective timeout 600s, reason: x"))
                .isEqualTo(DaErrorCodes.TIMEOUT);
        assertThat(DaErrorCodes.fromMessage(
                "BaseError: model call rate limited by provider, reason: x; retry exhausted"))
                .isEqualTo(DaErrorCodes.RATE_LIMITED);
        assertThat(DaErrorCodes.fromMessage(
                "BaseError: model call rejected: insufficient balance or quota, reason: x"))
                .isEqualTo(DaErrorCodes.QUOTA_EXCEEDED);
        assertThat(DaErrorCodes.fromMessage(
                "BaseError: model call authentication failed permanently, reason: x"))
                .isEqualTo(DaErrorCodes.AUTH_FAILED);
        assertThat(DaErrorCodes.fromMessage(
                "BaseError: model call rejected: prompt or context too long, reason: x"))
                .isEqualTo(DaErrorCodes.CONTEXT_TOO_LONG);
    }

    @Test
    void guidanceOf_classifiedCodes_appendsActionableText() {
        // Given / When / Then：欠费/认证失效附处置文案，其余码无文案
        assertThat(DaErrorCodes.guidanceOf(DaErrorCodes.QUOTA_EXCEEDED)).contains("充值");
        assertThat(DaErrorCodes.guidanceOf(DaErrorCodes.AUTH_FAILED)).contains("API Key");
        assertThat(DaErrorCodes.guidanceOf(DaErrorCodes.TIMEOUT)).isEmpty();
        assertThat(DaErrorCodes.guidanceOf(DaErrorCodes.INTERNAL)).isEmpty();
    }
}
