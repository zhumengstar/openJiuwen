/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.api.calltree;

/**
 * 调用树相对于服务端实际调用过程的完整度。
 *
 * @since 2026-07-27
 */
public enum Completeness {
    LIVE,

    PARTIAL,

    DEGRADED,

    /**
     * @deprecated 恢复后的调用树统一使用 {@link #PARTIAL}；保留该值仅用于源码兼容。
     */
    @Deprecated(since = "2026-08-29", forRemoval = false)
    RECOVERED_REPLAYED,

    /**
     * @deprecated 恢复后的调用树统一使用 {@link #PARTIAL}；保留该值仅用于源码兼容。
     */
    @Deprecated(since = "2026-08-29", forRemoval = false)
    RECOVERED_CURRENT_STATE,

    /**
     * @deprecated BLOCKING/ASYNC 不创建 CallTreeSnapshot；保留该值仅用于源码兼容。
     */
    @Deprecated(since = "2026-08-29", forRemoval = false)
    UNAVAILABLE_FOR_MODE
}
