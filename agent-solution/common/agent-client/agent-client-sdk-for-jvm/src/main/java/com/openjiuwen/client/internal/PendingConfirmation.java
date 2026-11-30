/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.internal;

import com.openjiuwen.client.api.ToolConfirmation;

import java.util.concurrent.atomic.AtomicReference;

/**
 * 一条已投递给业务的护栏确认（L2 Feat-Func-041 §5.2）。只在内存中，不落状态存储。
 *
 * <p>状态机：
 * <pre>
 * PENDING --claim--&gt; SUBMITTED --服务端出现后续进展--&gt; ANSWERED
 * PENDING --关闭--&gt; CLOSED
 * </pre>
 * 单飞门只允许从 {@link State#PENDING} 抢一次。提交失败不会把本对象退回 {@link State#PENDING}：
 * 是否还能再答以服务端为准，服务端仍在等这条确认时由登记表换上一条新的上下文重新投递。
 *
 * @since 2026-09-17
 */
final class PendingConfirmation {
    private final String invocationRef;
    private final ToolConfirmation confirmation;
    private final AtomicReference<State> state = new AtomicReference<>(State.PENDING);
    private volatile Claimant answeredBy;
    private volatile boolean submitFailed;

    PendingConfirmation(String invocationRef, ToolConfirmation confirmation) {
        this.invocationRef = invocationRef;
        this.confirmation = confirmation;
    }

    String invocationRef() {
        return invocationRef;
    }

    ToolConfirmation confirmation() {
        return confirmation;
    }

    State state() {
        return state.get();
    }

    Claimant answeredBy() {
        return answeredBy;
    }

    /**
     * 单飞门：只有第一个回答方成功，成功后进入已提交。
     *
     * @param claimant 回答方
     * @return 抢到返回 true
     */
    boolean claim(Claimant claimant) {
        if (!state.compareAndSet(State.PENDING, State.SUBMITTED)) {
            return false;
        }
        answeredBy = claimant;
        return true;
    }

    /**
     * 提交之后服务端已有后续进展：已提交转为已回答。
     */
    void markAnswered() {
        state.compareAndSet(State.SUBMITTED, State.ANSWERED);
    }

    /**
     * 续发请求失败：记下失败，等服务端确认它仍在等这条确认后再重新打开。
     */
    void markSubmitFailed() {
        if (state.get() == State.SUBMITTED) {
            submitFailed = true;
        }
    }

    /**
     * 服务端再次要求回答同一工具调用时，能否换上新的上下文重新投递。
     *
     * <p>已回答（提交后服务端已继续执行，又重新要求确认）或提交失败的可以；
     * 等待回答中、已提交还没有结果、已关闭的都视为重复到达。
     *
     * @return 可重新打开返回 true
     */
    boolean reopenable() {
        State current = state.get();
        return current == State.ANSWERED || (current == State.SUBMITTED && submitFailed);
    }

    /**
     * 未回答时关闭；已提交或已回答的保持不变。
     */
    void close() {
        state.compareAndSet(State.PENDING, State.CLOSED);
    }

    /**
     * 确认上下文状态。
     */
    enum State {
        /** 等待回答。 */
        PENDING,
        /** 已提交（用户或超时），还没看到服务端的后续进展。 */
        SUBMITTED,
        /** 提交之后服务端已有后续进展。 */
        ANSWERED,
        /** 调用或客户端已关闭。 */
        CLOSED
    }

    /**
     * 回答方。
     */
    enum Claimant {
        /** 业务调用 respondToConfirmation。 */
        USER,
        /** 确认超时自动拒绝。 */
        TIMEOUT
    }
}
