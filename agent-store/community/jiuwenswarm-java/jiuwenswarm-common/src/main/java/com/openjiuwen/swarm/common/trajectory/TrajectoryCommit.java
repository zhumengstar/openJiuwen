/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.trajectory;

/**
 * Notification fired after the per-session writer commits records or frames.
 *
 * <p>The AgentServer turns commits into {@code trace.updated} WS hints; the
 * hint is only a watermark — browsers fetch new data over the HTTP routes.</p>
 *
 * @param sessionId session the records belong to
 * @param traceId trace id of the committed record
 * @param revision session-wide mutation watermark after the commit
 * @param frameSeq session-wide stream-frame watermark after the commit
 * @param storeEpoch store epoch guarding browser-side rebuilds
 * @param lifecycle lifecycle of the committed record: {@code running} or
 *                {@code final}
 * @since 0.2.5
 */
public record TrajectoryCommit(String sessionId, String traceId, long revision, long frameSeq,
                               String storeEpoch, String lifecycle) {
}
