/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * DA 中断回答请求模型。
 *
 * @param answer 用户回答文本
 * @param toolCallId 回答针对的权限确认工具调用 id（可选；不带时回填最近一个挂起的确认）
 * @since 0.1.1
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DaAnswerRequest(String answer, String toolCallId) {
}
