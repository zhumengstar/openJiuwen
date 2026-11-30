/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.handler;

import com.openjiuwen.studio.dsl.controller.common.Message;
import com.openjiuwen.studio.dsl.controller.common.Task;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;

import java.util.Iterator;
import java.util.Map;
import java.util.Optional;

/**
 * Handler base class, mirroring the Python
 * {@code jiuwen/controller/task_executor/handler/base_handler.py:BaseHandler}.
 *
 * @since 0.1.1
 */
public abstract class BaseHandler {
    private final ContextManager contextManager;

    /**
     * Python {@code BaseHandler(context_manager)} parity.
     *
     * @param contextManager context manager
     * @since 0.1.1
     */
    protected BaseHandler(ContextManager contextManager) {
        this.contextManager = contextManager;
    }

    /**
     * contextManager.
     *
     * @return context manager
     * @since 0.1.1
     */
    public ContextManager getContextManager() {
        return contextManager;
    }

    /**
     * Python {@code _get_nested_value} parity — safe dotted-path lookup {@code a.b.c}.
     *
     * @param data data map
     * @param path dotted path
     * @return value at the path or empty when any segment is missing
     * @since 0.1.1
     */
    public static Optional<Object> getNestedValue(Map<String, Object> data, String path) {
        if (data == null) {
            return Optional.empty();
        }
        String[] keys = path.split("\\.");
        Object current = data;
        for (String key : keys) {
            if (current instanceof Map<?, ?> map && map.containsKey(key)) {
                current = map.get(key);
            } else {
                return Optional.empty();
            }
        }
        return Optional.ofNullable(current);
    }

    /**
     * Python {@code _set_nested_value} parity — set value at a dotted path {@code a.b.c}.
     *
     * @param target target map
     * @param path dotted path
     * @param value value
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    public static void setNestedValue(Map<String, Object> target, String path, Object value) {
        String[] keys = path.split("\\.");
        Map<String, Object> current = target;
        for (int i = 0; i < keys.length - 1; i++) {
            Object next = current.get(keys[i]);
            if (!(next instanceof Map<?, ?> map)) {
                Map<String, Object> fresh = new java.util.LinkedHashMap<>();
                current.put(keys[i], fresh);
                current = fresh;
            } else {
                current = (Map<String, Object>) map;
            }
        }
        current.put(keys[keys.length - 1], value);
    }

    /**
     * Python {@code handle} abstract parity — sync task handling.
     *
     * @param task task
     * @param context context map
     * @return result message
     * @since 0.1.1
     */
    public abstract Message handle(Task task, Map<String, Object> context);

    /**
     * Python {@code astream_handle} abstract parity — streaming task handling.
     *
     * @param task task
     * @return stream chunk iterator
     * @since 0.1.1
     */
    public abstract Iterator<Object> astreamHandle(Task task);
}
