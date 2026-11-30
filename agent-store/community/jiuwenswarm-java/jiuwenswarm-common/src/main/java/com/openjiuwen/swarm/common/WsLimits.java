package com.openjiuwen.swarm.common;

/**
 * Shared WebSocket payload limits for Gateway and AgentServer links.
 *
 * <p>Mirrors {@code jiuwenswarm/common/ws_limits.py}.
 */
public final class WsLimits {

    /** Gateway ↔ AgentServer internal link (streaming events, no large file base64). */
    public static final int AGENT_WS_MAX_MESSAGE_BYTES = 8 * (1 << 20);   // 8 MB
    public static final int AGENT_WS_SEND_BUDGET_BYTES = 6 * (1 << 20);  // 6 MB

    /**
     * Browser ↔ WebChannel: {@code document.persist} may carry large base64 payloads.
     * Keep headroom above the document size limit for base64 + JSON overhead.
     */
    public static final int WEB_WS_MAX_MESSAGE_BYTES = 100 * (1 << 20);  // 100 MB

    private WsLimits() {
    }
}
