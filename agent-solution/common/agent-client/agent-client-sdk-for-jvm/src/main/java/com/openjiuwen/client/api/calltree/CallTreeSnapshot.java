/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.api.calltree;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 一次 invocation 在某一 revision 的完整、不可变调用树视图。
 *
 * @since 2026-07-27
 */
public record CallTreeSnapshot(CallTreeNode root, long revision, Completeness completeness,
        SpeakingPhase speakingPhase, NodeKey currentSpeaker, Set<NodeKey> activeSpeakers,
        NodeKey lastObservedSpeaker, Instant observedAt,
        List<CallTreeDiagnostic> diagnostics) {
    public CallTreeSnapshot {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(completeness, "completeness");
        Objects.requireNonNull(speakingPhase, "speakingPhase");
        lastObservedSpeaker = lastObservedSpeaker == null ? currentSpeaker : lastObservedSpeaker;
        currentSpeaker = currentSpeaker == null ? lastObservedSpeaker : currentSpeaker;
        activeSpeakers = activeSpeakers == null
                ? Set.of() : Collections.unmodifiableSet(new LinkedHashSet<>(activeSpeakers));
        observedAt = observedAt == null ? Instant.now() : observedAt;
        diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
    }

    /**
     * 兼容原七参数构造器；currentSpeaker 语义等同 lastObservedSpeaker。
     *
     * @param root 根节点
     * @param revision 修订号
     * @param completeness 完整度
     * @param speakingPhase 发言阶段
     * @param currentSpeaker 最近观察到的发言者
     * @param observedAt 观测时间
     * @param diagnostics 诊断信息
     */
    public CallTreeSnapshot(CallTreeNode root, long revision, Completeness completeness,
            SpeakingPhase speakingPhase, NodeKey currentSpeaker, Instant observedAt,
            List<CallTreeDiagnostic> diagnostics) {
        this(root, revision, completeness, speakingPhase, currentSpeaker,
                currentSpeaker == null ? Set.of() : Set.of(currentSpeaker),
                currentSpeaker, observedAt, diagnostics);
    }

    /**
     * 兼容原六参数构造器。
     *
     * @param root 根节点
     * @param revision 修订号
     * @param completeness 完整度
     * @param speakingPhase 发言阶段
     * @param currentSpeaker 当前发言者
     * @param observedAt 观测时间
     */
    public CallTreeSnapshot(CallTreeNode root, long revision, Completeness completeness,
            SpeakingPhase speakingPhase, NodeKey currentSpeaker, Instant observedAt) {
        this(root, revision, completeness, speakingPhase, currentSpeaker, observedAt, List.of());
    }
}
