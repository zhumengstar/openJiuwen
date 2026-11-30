/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.api.v2;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * D4 request body: the opaque route handle issued by D1.
 *
 * @param routeHandle the opaque route handle ({@code rh1:...})
 * @since 0.1.0 (2026)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ResolveRequestBody(String routeHandle) {
}
