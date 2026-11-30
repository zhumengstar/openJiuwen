/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.session;

/** Result of an idempotent session creation request. */
public record SessionCreateResult(SessionMetadata metadata, boolean created) {
}
