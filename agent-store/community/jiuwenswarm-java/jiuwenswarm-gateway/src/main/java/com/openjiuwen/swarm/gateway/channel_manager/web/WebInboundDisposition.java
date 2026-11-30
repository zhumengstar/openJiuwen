/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.web;

/** Result of the Gateway's upstream dispatch decision for one Web request. */
public enum WebInboundDisposition {
    /** Continue with the registered local method handler (typically an immediate ACK). */
    CONTINUE_LOCAL,
    /** The upstream dispatcher fully owns the request; no local response is sent. */
    HANDLED
}
