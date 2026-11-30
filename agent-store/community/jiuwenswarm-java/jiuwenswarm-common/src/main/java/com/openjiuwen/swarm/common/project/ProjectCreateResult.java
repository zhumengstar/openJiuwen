/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.project;

/**
 * Result of an atomic project create-or-restore operation.
 *
 * @since 0.2.5
 */
public record ProjectCreateResult(ProjectMetadata project, boolean restored) {
}
