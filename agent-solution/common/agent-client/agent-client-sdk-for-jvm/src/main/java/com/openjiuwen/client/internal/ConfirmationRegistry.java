/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.internal;

import com.openjiuwen.client.api.ToolConfirmation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;

/**
 * 护栏确认上下文表（L2 Feat-Func-041 §4.4）。
 *
 * <p>以"调用句柄 + 工具调用标识"两级键隔离：不同调用里同名的工具调用标识互不干扰。
 * 调用结束或关闭后，上下文保留为已回答 / 已关闭，便于给出准确的提交错误；
 * 最近 {@value #MAX_RETIRED_INVOCATIONS} 个结束的调用之外的上下文会被回收。
 *
 * @since 2026-09-17
 */
final class ConfirmationRegistry {
    static final int MAX_RETIRED_INVOCATIONS = 256;

    private final ConcurrentMap<String, Map<String, PendingConfirmation>> byInvocation = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<String> retired = new ConcurrentLinkedQueue<>();
    private volatile boolean closed;

    /**
     * 登记一条服务端要求回答的确认。
     *
     * <p>同键不存在时新登记；同键已存在且可重新打开（{@link PendingConfirmation#reopenable()}）时换上新的上下文，
     * 对应"提交后服务端又要求回答同一工具调用"与"提交失败而服务端仍在等"两种情况。其余视为重复到达。
     *
     * @param invocationRef 调用句柄
     * @param confirmation 确认内容
     * @return 需要向业务投递返回 true；重复到达或已关闭返回 false
     */
    boolean register(String invocationRef, ToolConfirmation confirmation) {
        if (closed) {
            return false;
        }
        Map<String, PendingConfirmation> entries = byInvocation.computeIfAbsent(invocationRef,
                ignored -> Collections.synchronizedMap(new LinkedHashMap<>()));
        synchronized (entries) {
            PendingConfirmation existing = entries.get(confirmation.toolCallId());
            if (existing != null && !existing.reopenable()) {
                return false;
            }
            entries.put(confirmation.toolCallId(), new PendingConfirmation(invocationRef, confirmation));
            return true;
        }
    }

    /**
     * 续发响应表明服务端仍在等某次提交所回答的确认：换上新的上下文。
     *
     * <p>只替换仍是这次提交的那条上下文，已被其他路径重新打开的不再重复处理。
     *
     * @param submitted 提交时抢到的上下文
     * @param confirmation 服务端当前下发的确认内容
     * @return 替换成功（需要向业务投递）返回 true
     */
    boolean reopen(PendingConfirmation submitted, ToolConfirmation confirmation) {
        if (closed) {
            return false;
        }
        Map<String, PendingConfirmation> entries = byInvocation.get(submitted.invocationRef());
        if (entries == null) {
            return false;
        }
        synchronized (entries) {
            if (entries.get(confirmation.toolCallId()) != submitted
                    || submitted.state() == PendingConfirmation.State.CLOSED) {
                return false;
            }
            entries.put(confirmation.toolCallId(), new PendingConfirmation(submitted.invocationRef(), confirmation));
            return true;
        }
    }

    /**
     * 该工具调用的确认是否已提交、还没看到服务端结果。
     *
     * @param invocationRef 调用句柄
     * @param toolCallId 工具调用标识
     * @return 已提交且无结果返回 true
     */
    boolean isAwaitingResult(String invocationRef, String toolCallId) {
        return find(invocationRef, toolCallId)
                .map(p -> p.state() == PendingConfirmation.State.SUBMITTED)
                .orElse(false);
    }

    /**
     * 服务端出现后续进展：该调用上已提交的确认都转为已回答。
     *
     * @param invocationRef 调用句柄
     * @param exceptToolCallId 不参与本次推进的工具调用标识，可为 null
     */
    void markProgress(String invocationRef, String exceptToolCallId) {
        Map<String, PendingConfirmation> entries = byInvocation.get(invocationRef);
        if (entries == null) {
            return;
        }
        synchronized (entries) {
            for (Map.Entry<String, PendingConfirmation> e : entries.entrySet()) {
                if (!e.getKey().equals(exceptToolCallId)) {
                    e.getValue().markAnswered();
                }
            }
        }
    }

    /**
     * 查找确认上下文。
     *
     * @param invocationRef 调用句柄
     * @param toolCallId 工具调用标识
     * @return 上下文
     */
    Optional<PendingConfirmation> find(String invocationRef, String toolCallId) {
        Map<String, PendingConfirmation> entries = byInvocation.get(invocationRef);
        return entries == null ? Optional.empty() : Optional.ofNullable(entries.get(toolCallId));
    }

    /**
     * 单飞门：只有第一个调用者拿到上下文。
     *
     * @param invocationRef 调用句柄
     * @param toolCallId 工具调用标识
     * @param claimant 回答方
     * @return 抢到时返回上下文
     */
    Optional<PendingConfirmation> claim(String invocationRef, String toolCallId,
            PendingConfirmation.Claimant claimant) {
        return find(invocationRef, toolCallId).filter(p -> p.claim(claimant));
    }

    /**
     * 该调用是否还有待回答的确认。
     *
     * @param invocationRef 调用句柄
     * @return 有返回 true
     */
    boolean hasPending(String invocationRef) {
        return !pending(invocationRef).isEmpty();
    }

    /**
     * 该调用待回答的确认，按登记顺序。
     *
     * @param invocationRef 调用句柄
     * @return 待回答确认
     */
    List<ToolConfirmation> pending(String invocationRef) {
        Map<String, PendingConfirmation> entries = byInvocation.get(invocationRef);
        if (entries == null) {
            return List.of();
        }
        List<ToolConfirmation> out = new ArrayList<>();
        synchronized (entries) {
            for (PendingConfirmation p : entries.values()) {
                if (p.state() == PendingConfirmation.State.PENDING) {
                    out.add(p.confirmation());
                }
            }
        }
        return List.copyOf(out);
    }

    /**
     * 调用结束或关闭：未回答的置为已关闭，已回答的保持不变，并进入回收队列。
     *
     * @param invocationRef 调用句柄
     */
    void closeInvocation(String invocationRef) {
        Map<String, PendingConfirmation> entries = byInvocation.get(invocationRef);
        if (entries == null) {
            return;
        }
        synchronized (entries) {
            entries.values().forEach(PendingConfirmation::close);
        }
        if (!retired.contains(invocationRef)) {
            retired.add(invocationRef);
        }
        while (retired.size() > MAX_RETIRED_INVOCATIONS) {
            String expired = retired.poll();
            if (expired != null) {
                byInvocation.remove(expired);
            }
        }
    }

    /**
     * 客户端关闭：全部上下文置为已关闭，之后不再登记。
     */
    void closeAll() {
        closed = true;
        for (Map<String, PendingConfirmation> entries : byInvocation.values()) {
            synchronized (entries) {
                entries.values().forEach(PendingConfirmation::close);
            }
        }
    }

    /**
     * 客户端是否已关闭。
     *
     * @return 已关闭返回 true
     */
    boolean isClosed() {
        return closed;
    }
}
