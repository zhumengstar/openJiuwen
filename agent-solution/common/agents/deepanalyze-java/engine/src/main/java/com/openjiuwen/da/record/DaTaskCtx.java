/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.record;

/**
 * 任务执行上下文（记录写机制的落键面）——taskId／会话／租户三键从
 * ServeRequest.metadata 提取（提取点见 DaRecordingObserverFactory）。
 *
 * @param taskId A2A taskId（A2A 路径 runtime.parentTaskId；compat 路径
 *               da.run.task_id；可空——无taskId 时 a2a_task_id 落空）
 * @param sessionId 会话 id（conversationId）
 * @param tenantId 租户（da.run.tenant_id；缺省 default-user——与 DA 现状
 *                 tenantOf 缺省一致）
 */
public record DaTaskCtx(String taskId, String sessionId, String tenantId) {
}
