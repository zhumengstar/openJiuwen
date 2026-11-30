/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * DA 兼容端点流式通道依赖组（构造参数聚合，门禁方法参数上限纪律）。
 *
 * @param buffer 事件缓冲
 * @param registry 任务注册表
 * @param taskExecutor 任务执行桥
 * @param properties 兼容层配置
 * @param objectMapper JSON 序列化
 * @since 0.1.1
 */
public record DaCompatChannel(DaTaskEventBuffer buffer, DaTaskRegistry registry, DaTaskExecutor taskExecutor,
        DaCompatProperties properties, ObjectMapper objectMapper,
        java.util.List<com.openjiuwen.agents.reactrails.toolkit.ToolContract> toolContracts) {
}
