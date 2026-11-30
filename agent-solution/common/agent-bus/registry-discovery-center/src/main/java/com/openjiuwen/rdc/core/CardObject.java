/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

/**
 * Embedded card object on the discovery face (D1/D2/D3, FEAT-048 L2 §5.1):
 * the flat intersection fields stay a server-side surface, while the
 * guaranteed {@code rawJson} fallback carries the original card JSON so
 * consumers deserialize faithfully (no field fabrication).
 *
 * @param name the card identifier (equals the agentId)
 * @param rawJson the original agent card JSON, guaranteed non-blank
 * @since 0.1.0 (2026)
 */
public record CardObject(String name, String rawJson) {
    // 仅规范构造器，无额外成员。
}
