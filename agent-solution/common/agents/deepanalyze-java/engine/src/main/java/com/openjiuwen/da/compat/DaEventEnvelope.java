/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

/**
 * DA 事件信封：缓冲存储与 SSE 线格式的承载对象。
 *
 * <p>线格式三字段（id/event/data）加两个内部字段（seq 为重放连续性判据，timestamp
 * 供排障与 GC）；id 形态为 {taskId}-{seq}，是 Last-Event-ID 重连的续传键。</p>
 *
 * @param id 全局唯一事件 id（{taskId}-{seq}）
 * @param event DA 事件名
 * @param data 事件载荷（线格式单行 JSON 的源对象）
 * @param seq 任务内单调递增序号（从 1 开始，缓冲赋值）
 * @param timestamp 产生时刻（毫秒）
 * @since 0.1.1
 */
public record DaEventEnvelope(String id, String event, Object data, long seq, long timestamp) {
}
