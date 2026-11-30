/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.governance;

/**
 * Standard-face projection of a stable governance code: the numeric JSON-RPC
 * code plus the retryable flag (L2 §7.3 mapping; unlisted codes are fail-safe
 * -32603 / not retryable). Package-private so {@link JsonRpcError#ofFace} can
 * take the mapping as one argument.
 *
 * @param numericCode numeric JSON-RPC code of the standard face
 * @param retryable {@code error.data.retryable} of the standard face
 */
record FaceMapping(int numericCode, boolean retryable) {
}
