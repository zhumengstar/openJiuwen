/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.model;

import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

/**
 * 错误事件（对齐前端 {@code {type:'error', error}}）。runtime 内部异常或 SDK error chunk
 * 映射为 ErrorEvent；api 层（Phase 3b SseStreamPump）把 error 文本截 1000 字后发帧。
 *
 * @since 0.1.0
 */
@Data
@SuperBuilder
@NoArgsConstructor
@EqualsAndHashCode(callSuper = true)
public class ErrorEvent extends AgentEvent {
    private String error;
}
