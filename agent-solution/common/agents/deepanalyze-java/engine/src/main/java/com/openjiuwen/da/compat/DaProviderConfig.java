/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

/**
 * DA provider 配置（共享 PG settings 表 providers 行的数组元素投影）。
 *
 * @param id provider id
 * @param name 名称
 * @param type 类型（anthropic-compatible 走 /messages 探测，其余走 OpenAI 兼容探测）
 * @param endpoint 基础地址
 * @param apiKey API 密钥
 * @param model 模型名
 * @since 0.1.1
 */
public record DaProviderConfig(String id, String name, String type, String endpoint, String apiKey, String model) {
}
