/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.runner;

/**
 * Message intervention hook (L2 §3.10, Python {@code on_send} hook registered via
 * {@code add_intervention_handler}).
 *
 * <p>Handlers run in member dispatch order before the message reaches the member; a handler
 * returns the (possibly rewritten) message. Handler failures are logged and skipped — they never
 * interrupt the main flow (L2 §2.5).</p>
 *
 * @since 0.1.1
 */
@FunctionalInterface
public interface InterventionHandler {
    /**
     * Python {@code on_send(message, sender, recipient, message_id)} parity — intercepts the
     * message before member dispatch.
     *
     * @param message message being dispatched
     * @param sender sender id (may be null)
     * @param recipient target member id
     * @param messageId envelope id
     * @return rewritten message (or the original one untouched)
     * @since 0.1.1
     */
    Object onSend(Object message, Object sender, Object recipient, String messageId);
}
