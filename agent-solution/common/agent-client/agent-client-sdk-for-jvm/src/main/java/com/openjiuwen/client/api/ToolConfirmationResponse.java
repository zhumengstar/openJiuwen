/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.api;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 业务对一次工具确认的回答（FEAT-041，L2 Feat-Func-041 §2.3）。
 *
 * <p>由 {@link #resume}、{@link #reject}、{@link #cancel} 三个工厂构造，交给
 * {@link AgentClient#respondToConfirmation} 提交。
 *
 * @since 2026-09-17
 */
public final class ToolConfirmationResponse {
    private final String invocationRef;
    private final String toolCallId;
    private final ToolConfirmation.ConfirmAction action;
    private final String feedback;
    private final String idempotencyKey;

    private ToolConfirmationResponse(String invocationRef, String toolCallId,
            ToolConfirmation.ConfirmAction action, String feedback, String idempotencyKey) {
        this.invocationRef = requireText(invocationRef, "invocationRef");
        this.toolCallId = requireText(toolCallId, "toolCallId");
        this.action = Objects.requireNonNull(action, "action");
        this.feedback = feedback;
        this.idempotencyKey = requireText(idempotencyKey, "idempotencyKey");
    }

    /**
     * 允许执行。
     *
     * @param invocationRef 收到确认事件的调用句柄
     * @param toolCallId 确认事件里的工具调用标识
     * @return 回答
     */
    public static ToolConfirmationResponse resume(String invocationRef, String toolCallId) {
        return new ToolConfirmationResponse(invocationRef, toolCallId,
                ToolConfirmation.ConfirmAction.RESUME, null, newKey());
    }

    /**
     * 拒绝本次工具调用。
     *
     * @param invocationRef 收到确认事件的调用句柄
     * @param toolCallId 确认事件里的工具调用标识
     * @param feedback 给模型的拒绝说明，可为 null
     * @return 回答
     */
    public static ToolConfirmationResponse reject(String invocationRef, String toolCallId, String feedback) {
        return new ToolConfirmationResponse(invocationRef, toolCallId,
                ToolConfirmation.ConfirmAction.REJECT, feedback, newKey());
    }

    /**
     * 取消整个任务。
     *
     * @param invocationRef 收到确认事件的调用句柄
     * @param toolCallId 确认事件里的工具调用标识
     * @param feedback 取消说明，可为 null
     * @return 回答
     */
    public static ToolConfirmationResponse cancel(String invocationRef, String toolCallId, String feedback) {
        return new ToolConfirmationResponse(invocationRef, toolCallId,
                ToolConfirmation.ConfirmAction.CANCEL, feedback, newKey());
    }

    /**
     * 指定幂等键，作为续发消息的 messageId；缺省自动生成。
     *
     * @param key 非空幂等键
     * @return 新回答
     */
    public ToolConfirmationResponse withIdempotencyKey(String key) {
        return new ToolConfirmationResponse(invocationRef, toolCallId, action, feedback, key);
    }

    /**
     * 调用句柄。
     *
     * @return 调用句柄
     */
    public String invocationRef() {
        return invocationRef;
    }

    /**
     * 工具调用标识。
     *
     * @return 工具调用标识
     */
    public String toolCallId() {
        return toolCallId;
    }

    /**
     * 确认动作。
     *
     * @return 确认动作
     */
    public ToolConfirmation.ConfirmAction action() {
        return action;
    }

    /**
     * 拒绝或取消说明；允许时恒为空。
     *
     * @return 说明
     */
    public Optional<String> feedback() {
        if (action == ToolConfirmation.ConfirmAction.RESUME || feedback == null || feedback.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(feedback);
    }

    /**
     * 幂等键。
     *
     * @return 幂等键
     */
    public String idempotencyKey() {
        return idempotencyKey;
    }

    private static String newKey() {
        return "confirm-" + UUID.randomUUID();
    }

    private static String requireText(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }
}
