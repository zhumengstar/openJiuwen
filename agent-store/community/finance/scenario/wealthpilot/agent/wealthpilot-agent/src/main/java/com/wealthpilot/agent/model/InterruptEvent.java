/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.model;

import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

/**
 * 中断事件（对齐前端 {@code {type:'interrupt', content}} 与 Python sse.py 的
 * message/result_type=interrupt 分支）。content 取自 answer 信封的 output。
 *
 * @since 0.1.0
 */
@Data
@SuperBuilder
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
public class InterruptEvent extends AgentEvent {
    private String content;
}
