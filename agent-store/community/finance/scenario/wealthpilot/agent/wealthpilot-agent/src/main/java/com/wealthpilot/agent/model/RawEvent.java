/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.model;

import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

/**
 * 前向兼容透传事件：未知 chunk 类型（不属于 text/reasoning/tool_call/final/error/interrupt）
 * 原样携带 payload，type 设为 chunk 的原始类型字符串。对齐 Python sse.py 兜底分支
 * {@code {"type": str(ctype or "event"), "data": out}}。api 层可按需透传或忽略。
 *
 * @since 0.1.0
 */
@Data
@SuperBuilder
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
public class RawEvent extends AgentEvent {
    /**
     * chunk 原始 payload（通常为 Map，键原样不做命名转换）
     */
    private Object data;
}
