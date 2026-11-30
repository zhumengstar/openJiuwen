/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.openjiuwen.service.spec.dto.ServeRequest;

/**
 * 一次 DA 任务执行的上下文（执行桥入参聚合，随中断回答续跑复用同一 taskId 重建）。
 *
 * @param taskId 任务 id
 * @param request 映射后的服务请求
 * @param translator 事件翻译泵（per-run；续跑新建）
 * @param buffer 事件缓冲
 * @param record 注册表运行态记录（取消标志与待答标记的载体）
 * @since 0.1.1
 */
public record DaTaskExecution(String taskId, ServeRequest request, DaEventTranslator translator,
        DaTaskEventBuffer buffer, DaTaskRecord record) {
}
