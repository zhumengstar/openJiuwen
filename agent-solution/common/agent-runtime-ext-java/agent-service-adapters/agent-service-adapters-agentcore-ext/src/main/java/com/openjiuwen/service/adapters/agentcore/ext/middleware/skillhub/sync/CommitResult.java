/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

/** Cleanup failure does not undo a durable manifest commit. */
public record CommitResult(PublishedSkillSnapshot snapshot, boolean committed, boolean cleanupPending) {
}
