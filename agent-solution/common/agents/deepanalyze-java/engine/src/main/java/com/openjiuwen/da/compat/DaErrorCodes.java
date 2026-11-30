/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.openjiuwen.service.adapters.agentcore.ext.concurrency.ExtFailureCodes;
import com.openjiuwen.service.spec.exception.AgentExecutionException;

import java.util.Locale;
import java.util.Optional;

/**
 * core 错误表面到 DA ENGINE_xxx 错误码的集中映射（适配层唯一维护点）。
 *
 * <p>映射分三层：结构化失败码优先（ext 经 AgentExecutionException 的 AgentFailureDescriptor
 * 透出，见 {@link #fromFailure}）；结构化文本层按 core 分类错误（181008-181012）的稳定模板
 * 签名精确命中——超时按 phase 三段（连接/流空闲/按次）随错误文本细分展示，限流/
 * 欠费/认证失效/上下文超限各有专码，欠费与认证失效经 {@link #guidanceOf}
 * 附处置文案；启发式层为旧文本特征兜底。错误事件信封在 {taskId, error}
 * 之外附加 code 字段（增量字段，DA 前端对未知字段容忍）。</p>
 *
 * @since 0.1.1
 */
public final class DaErrorCodes {
    /** 模型调用失败（连接拒绝、鉴权失败、模型侧 5xx 等）。 */
    public static final String MODEL_ERROR = "ENGINE_MODEL_ERROR";

    /** 超时（模型调用/工具调用/总时限；模型调用超时按 phase 三段随文本细分）。 */
    public static final String TIMEOUT = "ENGINE_TIMEOUT";

    /** 工具执行失败。 */
    public static final String TOOL_ERROR = "ENGINE_TOOL_ERROR";

    /** 入参校验失败。 */
    public static final String VALIDATION = "ENGINE_VALIDATION";

    /** 兜底：未归类内部错误。 */
    public static final String INTERNAL = "ENGINE_INTERNAL";

    /**
     * 拥塞类失败（issue #389：会话槽位忙拒绝、执行池饱和等限流语义）。同步口 collectSyncResult
     * 的失败出口按本码分流（#473：BUSY→409，其余 500）；提交期池饱和另走 503 容量出口，不经此分流。
     * 会话忙优先由 ext 的结构化失败码 CONVERSATION_BUSY 判定（{@link #fromFailure}），文案启发式兜底。
     */
    public static final String BUSY = "ENGINE_BUSY";

    /** 模型服务商限流（181009，重试耗尽后终态）。 */
    public static final String RATE_LIMITED = "ENGINE_RATE_LIMITED";

    /** 余额或配额不足（181010，不可重试，附充值文案）。 */
    public static final String QUOTA_EXCEEDED = "ENGINE_QUOTA_EXCEEDED";

    /** 模型认证永久失效（181011，不可重试，附换钥文案）。 */
    public static final String AUTH_FAILED = "ENGINE_AUTH_FAILED";

    /** 提示词或上下文超模型上限（181012，不可重试）。 */
    public static final String CONTEXT_TOO_LONG = "ENGINE_CONTEXT_TOO_LONG";

    private static final String TIMEOUT_SIGNATURE = "model call timeout at";
    private static final String RATE_LIMIT_SIGNATURE = "rate limited by provider";
    private static final String QUOTA_SIGNATURE = "insufficient balance or quota";
    private static final String AUTH_SIGNATURE = "authentication failed permanently";
    private static final String CONTEXT_SIGNATURE = "prompt or context too long";

    // 生产者侧单源常量（ext 适配层）——见 ExtFailureCodes javadoc
    private static final String DESCRIPTOR_CONVERSATION_BUSY = ExtFailureCodes.CONVERSATION_BUSY;

    private DaErrorCodes() {
    }

    /**
     * 从失败异常映射错误码：结构化失败码优先——ext 会话槽位守卫经 AgentExecutionException 的
     * AgentFailureDescriptor 透出 CONVERSATION_BUSY（#473：判定不再受拒绝文案措辞影响）；无结构化码
     * 或未登记的码退回 {@link #fromMessage}。
     *
     * @param failure 失败异常（可为空）
     * @param message 展示用错误文本（文案映射的输入）
     * @return ENGINE_xxx 错误码
     */
    public static String fromFailure(Throwable failure, String message) {
        if (failure instanceof AgentExecutionException execution && execution.getDescriptor() != null
                && DESCRIPTOR_CONVERSATION_BUSY.equals(execution.getDescriptor().code())) {
            return BUSY;
        }
        return fromMessage(message);
    }

    /**
     * 从错误文本映射错误码（结构化签名优先，启发式特征兜底，顺序即优先级）。
     *
     * @param message 错误文本（可为空）
     * @return ENGINE_xxx 错误码
     */
    public static String fromMessage(String message) {
        if (message == null || message.isBlank()) {
            return INTERNAL;
        }
        String text = message.toLowerCase(Locale.ROOT);
        return fromStructuredSignature(text).orElseGet(() -> fromHeuristic(text));
    }

    /**
     * 错误码的处置文案（追加在错误文本后；无处置建议的码返回空串）。
     *
     * @param code ENGINE_xxx 错误码
     * @return 处置文案（空串表示无）
     */
    public static String guidanceOf(String code) {
        if (QUOTA_EXCEEDED.equals(code)) {
            return "（余额或配额不足，请充值后重试）";
        }
        if (AUTH_FAILED.equals(code)) {
            return "（认证已失效，请更换 API Key 后重试）";
        }
        return "";
    }

    private static Optional<String> fromStructuredSignature(String text) {
        if (text.contains(TIMEOUT_SIGNATURE)) {
            return Optional.of(TIMEOUT);
        }
        if (text.contains(RATE_LIMIT_SIGNATURE)) {
            return Optional.of(RATE_LIMITED);
        }
        if (text.contains(QUOTA_SIGNATURE)) {
            return Optional.of(QUOTA_EXCEEDED);
        }
        if (text.contains(AUTH_SIGNATURE)) {
            return Optional.of(AUTH_FAILED);
        }
        if (text.contains(CONTEXT_SIGNATURE)) {
            return Optional.of(CONTEXT_TOO_LONG);
        }
        return Optional.empty();
    }

    private static String fromHeuristic(String text) {
        if (text.contains("timeout") || text.contains("timed out")) {
            return TIMEOUT;
        }
        if (text.contains("validation") || text.contains("required") || text.contains("invalid")) {
            return VALIDATION;
        }
        if (text.contains("tool")) {
            return TOOL_ERROR;
        }
        if (text.contains("busy") || text.contains("saturated")) {
            return BUSY;
        }
        if (text.contains("model") || text.contains("llm") || text.contains("api key")
                || text.contains("connection")) {
            return MODEL_ERROR;
        }
        return INTERNAL;
    }
}
