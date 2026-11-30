/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

/**
 * 任务租户解析助手（FEAT-069——三消费面共用的单源：任务上下文在场取其
 * 租户，缺席回落 DEFAULT_TENANT）。
 *
 * @since 0.1.4
 */
public final class DaTenantResolver {
    private DaTenantResolver() {
    }

    /**
     * 解析当前租户。
     *
     * @return 上下文租户（缺席为 DEFAULT_TENANT）
     */
    public static String currentTenant() {
        return DaToolContextHolder.get().map(DaToolContext::tenantId)
                .orElse(defaultTenant());
    }

    /**
     * 缺省租户（单源投影）。
     *
     * @return 缺省租户标识
     */
    public static String defaultTenant() {
        return com.openjiuwen.da.compat.DaSharedPgRepository.DEFAULT_TENANT;
    }
}
