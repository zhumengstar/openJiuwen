/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

/**
 * D3 card directory page query (FEAT-048 L2 §2.1): full listing of the
 * registered agents of one tenant with their cards.
 *
 * @param tenantId caller tenant
 * @param limit page size, clamped server-side
 * @param continuationToken opaque pass-through token, null = first page
 * @since 0.1.0 (2026)
 */
public record CardPageQuery(String tenantId, Integer limit, String continuationToken) {

    /**
     * Default page size when the caller omits the limit parameter.
     */
    public static final int DEFAULT_LIMIT = 100;

    /**
     * Upper bound of one page regardless of the requested limit.
     */
    public static final int MAX_LIMIT = 500;
}
