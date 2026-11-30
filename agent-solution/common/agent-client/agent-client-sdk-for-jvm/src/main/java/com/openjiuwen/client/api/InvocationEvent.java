/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.api;

import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 调用过程中的标准化反馈事件（FEAT-006 §L-06、L2 Feat-Func-006 §2.3）。
 *
 * <p>所有事件都以客户端调用句柄 {@code invocationRef} 归集，业务无需感知服务端 {@code taskId}。
 * 使用 sealed + record，便于 {@code switch} 模式匹配穷尽处理。
 *
 * @since 2026-07-27
 */
public sealed interface InvocationEvent
        permits InvocationEvent.Accepted,
                InvocationEvent.StatusChanged,
                InvocationEvent.ContentDelta,
                InvocationEvent.InputRequired,
                InvocationEvent.ToolConfirmationRequired,
                InvocationEvent.ToolConfirmationTimedOut,
                InvocationEvent.ProtocolDiagnostic,
                InvocationEvent.ProgressUncertain,
                InvocationEvent.Completed,
                InvocationEvent.Failed {
    /**
     * 客户端拥有的调用句柄。
     *
     * @return 调用句柄
     */
    String invocationRef();

    /**
     * 调用已被受理。{@code diagnosticTaskRef} 仅用于诊断/日志，非业务主键。
     *
     * @param invocationRef 调用句柄
     * @param diagnosticTaskRef 诊断任务引用
     * @param conversationId 会话标识
     */
    record Accepted(String invocationRef, String diagnosticTaskRef, String conversationId)
            implements InvocationEvent {
        // 仅规范构造器，无额外成员。
    }

    /**
     * 状态投影发生变化。
     *
     * @param invocationRef 调用句柄
     * @param state 任务状态
     * @param terminal 是否终态
     */
    record StatusChanged(String invocationRef, TaskState state, boolean terminal)
            implements InvocationEvent {
        // 仅规范构造器，无额外成员。
    }

    /**
     * 增量输出内容（流式）。
     *
     * @param invocationRef 调用句柄
     * @param text 文本内容
     */
    record ContentDelta(String invocationRef, String text) implements InvocationEvent {
        // 仅规范构造器，无额外成员。
    }

    /**
     * 需要客户端提供输入。
     * <ul>
     * <li>{@code toolCall} 存在 —— 属于 client_tool 类型，SDK 会自动就地执行并续传（FEAT-007）。</li>
     * <li>{@code toolCall} 为空 —— 属于需要用户补充输入，业务应调用
     * {@link AgentClient#continueInput}。服务端下发了 SDK 不认识的中断种类时也走这一形态，
     * 并先投递 {@link ErrorCodes#INTERRUPT_KIND_UNSUPPORTED} 诊断。</li>
     * </ul>
     *
     * <p>护栏确认不使用本事件，见 {@link ToolConfirmationRequired}。
     *
     * @param invocationRef 调用句柄
     * @param toolCall 工具调用
     * @param prompt 提示文本
     */
    record InputRequired(String invocationRef, ToolCall toolCall, String prompt)
            implements InvocationEvent {
        /**
         * {@code toolCall} 存在与否由调用方判空；此处提供便捷包装。
         *
         * @return {@code toolCall} 存在与否由调用方判空；此处提供便捷包装。
         */
        public Optional<ToolCall> maybeToolCall() {
            return Optional.ofNullable(toolCall);
        }
    }

    /**
     * 服务端安全护栏要求用户确认一次工具调用（FEAT-041）。
     *
     * <p>每条待确认的工具调用投递一次，只投递给所属调用。业务渲染确认内容后，经
     * {@link AgentClient#respondToConfirmation} 回答；回答前后是同一个调用，后续进展继续出现在本事件流上。
     * 这类等待<b>不</b>走 {@link AgentClient#continueInput}。
     *
     * @param invocationRef 调用句柄
     * @param confirmation 确认内容
     */
    record ToolConfirmationRequired(String invocationRef, ToolConfirmation confirmation)
            implements InvocationEvent {
        // 仅规范构造器，无额外成员。
    }

    /**
     * 确认在配置的时限内未得到回答，SDK 已自动按拒绝提交。业务据此收起确认界面。
     *
     * @param invocationRef 调用句柄
     * @param toolCallId 超时的工具调用标识
     * @param timeout 配置的超时阈值
     */
    record ToolConfirmationTimedOut(String invocationRef, String toolCallId, Duration timeout)
            implements InvocationEvent {
        // 仅规范构造器，无额外成员。
    }

    /**
     * 非致命协议诊断。该事件不把服务端 Task 标记为失败；业务可记录或展示诊断信息。
     *
     * @param invocationRef 调用句柄
     * @param code 稳定诊断码
     * @param message 诊断信息
     */
    record ProtocolDiagnostic(String invocationRef, String code, String message)
            implements InvocationEvent {
    }

    /**
     * 当前观察窗口在非终态下结束，服务端进展<b>不确定</b>（<b>非</b>终态、<b>非</b>失败）。
     *
     * <p>典型来源是 SSE 在非终态下中断，且 SDK 的恢复/对账已无法继续确认进展。
     * 该事件只描述 Client 观察状态，不表示 Task 失败或终止。Gateway 可按其既有契约
     * 在快照上附带恢复线索（{@link InvocationSnapshot#recovery()}）；Runtime 观察失败会继续以事件流
     * {@code onError} 和异常完成的 {@code completion()} 明确结束本地观察。
     *
     * <p>调用方可据 {@link AgentClient#getInvocation} 稍后再次确认服务端状态。
     *
     * @param invocationRef 调用句柄
     * @param lastKnownState 中断前最后一次观测到的状态
     * @param reason 中断原因（诊断用，非错误码）
     */
    record ProgressUncertain(String invocationRef, TaskState lastKnownState, String reason)
            implements InvocationEvent {
        // 仅规范构造器，无额外成员。
    }

    /**
     * 调用完成（终态）。
     *
     * @param invocationRef 调用句柄
     * @param outputText 输出文本
     */
    record Completed(String invocationRef, String outputText) implements InvocationEvent {
        // 仅规范构造器，无额外成员。
    }

    /**
     * 调用失败（终态）。{@code errorCode} 为标准化错误分类，见 {@link ErrorCodes}。
     *
     * @param invocationRef 调用句柄
     * @param errorCode 错误码
     * @param message 消息文本
     * @param retryable 是否可退避重试
     */
    record Failed(String invocationRef, String errorCode, String message, boolean retryable)
            implements InvocationEvent {
        /**
         * 由错误码自动推断可重试性（{@link ErrorCodes#isRetryable}）。
         *
         * @param invocationRef 调用句柄
         * @param errorCode 错误码
         * @param message 消息文本
         */
        public Failed(String invocationRef, String errorCode, String message) {
            this(invocationRef, errorCode, message, ErrorCodes.isRetryable(errorCode));
        }
    }

    /**
     * 服务端请求的一次 client 工具调用意图（对应 runtime {@code _interrupt} 投影，见 Feat-Func-009）。
     * {@code toolName} 即客户端上报 ToolView 时使用的工具名（等于 toolId）。
     *
     * @param toolCallId 工具调用标识
     * @param toolName 工具名
     * @param arguments 工具参数
     * @param deadline 截止时间
     */
    record ToolCall(String toolCallId, String toolName, Map<String, Object> arguments, Duration deadline) {
        public ToolCall {
            arguments = (arguments == null)
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(arguments));
        }
    }
}
