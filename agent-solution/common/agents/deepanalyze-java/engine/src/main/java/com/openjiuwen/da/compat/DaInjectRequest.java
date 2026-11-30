/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * DA 注入消息请求模型。
 *
 * @param message 注入文本
 * @since 0.1.1
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DaInjectRequest(String message) {
}
