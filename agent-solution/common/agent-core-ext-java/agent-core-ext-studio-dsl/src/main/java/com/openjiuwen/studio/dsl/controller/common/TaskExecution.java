/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.common;

import com.openjiuwen.studio.dsl.controller.handler.BaseHandler;

/**
 * Task execution record, mirroring the Python
 * {@code jiuwen/controller/common/task.py:TaskExecution} dataclass
 * {@code (task, handler, last_message)}.
 *
 * @param <H> handler type (must be a {@link BaseHandler} subtype)
 * @since 0.1.1
 */
public class TaskExecution<H extends BaseHandler> {
    private final Task task;
    private final H handler;
    private Message lastMessage;

    /**
     * Python {@code TaskExecution(task, handler)} parity.
     *
     * @param task task
     * @param handler handler
     * @since 0.1.1
     */
    public TaskExecution(Task task, H handler) {
        this.task = task;
        this.handler = handler;
    }

    /**
     * task.
     *
     * @return task
     * @since 0.1.1
     */
    public Task getTask() {
        return task;
    }

    /**
     * handler.
     *
     * @return handler
     * @since 0.1.1
     */
    public H getHandler() {
        return handler;
    }

    /**
     * lastMessage.
     *
     * @return last message, may be null
     * @since 0.1.1
     */
    public Message getLastMessage() {
        return lastMessage;
    }

    /**
     * Sets lastMessage.
     *
     * @param lastMessage last message, may be null
     * @since 0.1.1
     */
    public void setLastMessage(Message lastMessage) {
        this.lastMessage = lastMessage;
    }
}
