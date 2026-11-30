/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.model;

import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

/**
 * 终局答案事件（对齐前端 {@code {type:'final', content}} 与 Python sse.py 的 message→final）。
 * content 取自 answer 信封 {@code payload.output.rounds[last].output}（见 AgentEventMapper）。
 *
 * @since 0.1.0
 */
@Data
@SuperBuilder
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
public class FinalEvent extends AgentEvent {
    private String content;
}
