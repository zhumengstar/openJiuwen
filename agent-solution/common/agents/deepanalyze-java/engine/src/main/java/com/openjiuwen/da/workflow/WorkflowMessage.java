/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

/**
 * 一条工作流消息（send_message 写入 / 编排调度器投影消费）。
 *
 * @param id 消息 id（会话内回执查询用）
 * @param from 发送方成员 id（可为空=系统）
 * @param target 目标成员 id 或 "all"
 * @param content 消息内容
 * @param sentAtMillis 发送时间（epoch 毫秒）
 * @since 0.1.3
 */
public record WorkflowMessage(String id, String from, String target, String content, long sentAtMillis) {
    /**
     * 构造消息（无 id，发送时间取当前）。
     *
     * @param from 发送方成员 id
     * @param target 目标成员 id 或 "all"
     * @param content 消息内容
     */
    public WorkflowMessage(final String from, final String target, final String content) {
        this("", from, target, content, System.currentTimeMillis());
    }
}
