/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.e2a;

import java.util.List;
import java.util.Set;

/**
 * E2A protocol constants — provenance, response kinds, ACP method names, wire-internal metadata keys.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.e2a.constants} module. All values are {@code public static final}
 * strings; collection-typed constants use immutable {@link List}/{@link Set}.
 *
 * @since 0.2.0
 */
public final class E2AConstants {

    private E2AConstants() {
    }

    // E2A provenance.source_protocol convention (extensible)
    public static final String E2A_SOURCE_PROTOCOL_E2A = "e2a";
    public static final String E2A_SOURCE_PROTOCOL_ACP = "acp";
    public static final String E2A_SOURCE_PROTOCOL_A2A = "a2a";

    // E2AResponse.status
    public static final String E2A_RESPONSE_STATUS_SUCCEEDED = "succeeded";
    public static final String E2A_RESPONSE_STATUS_FAILED = "failed";
    public static final String E2A_RESPONSE_STATUS_IN_PROGRESS = "in_progress";

    // E2AResponse.response_kind named constants
    public static final String E2A_RESPONSE_KIND_E2A_COMPLETE = "e2a.complete";
    public static final String E2A_RESPONSE_KIND_E2A_CHUNK = "e2a.chunk";
    public static final String E2A_RESPONSE_KIND_E2A_ERROR = "e2a.error";
    public static final String E2A_RESPONSE_KIND_ACP_SESSION_UPDATE = "acp.session_update";
    public static final String E2A_RESPONSE_KIND_ACP_PROMPT_RESULT = "acp.prompt_result";
    public static final String E2A_RESPONSE_KIND_ACP_JSONRPC_ERROR = "acp.jsonrpc_error";
    public static final String E2A_RESPONSE_KIND_ACP_OUTPUT_REQUEST = "acp.output_request";
    public static final String E2A_RESPONSE_KIND_A2A_TASK = "a2a.task";
    public static final String E2A_RESPONSE_KIND_A2A_MESSAGE = "a2a.message";
    public static final String E2A_RESPONSE_KIND_A2A_STREAM_EVENT = "a2a.stream_event";
    public static final String E2A_RESPONSE_KIND_CRON = "cron";
    public static final String E2A_RESPONSE_KIND_PLAN_APPROVAL_REQUIRED = "plan.approval_required";
    public static final String E2A_RESPONSE_KIND_EXT = "ext";

    /** Canonical response-kind list (runtime source of truth). */
    public static final List<String> E2A_RESPONSE_KINDS = List.of(
            E2A_RESPONSE_KIND_E2A_COMPLETE,
            E2A_RESPONSE_KIND_E2A_CHUNK,
            E2A_RESPONSE_KIND_E2A_ERROR,
            E2A_RESPONSE_KIND_ACP_SESSION_UPDATE,
            E2A_RESPONSE_KIND_ACP_PROMPT_RESULT,
            E2A_RESPONSE_KIND_ACP_JSONRPC_ERROR,
            E2A_RESPONSE_KIND_ACP_OUTPUT_REQUEST,
            E2A_RESPONSE_KIND_A2A_TASK,
            E2A_RESPONSE_KIND_A2A_MESSAGE,
            E2A_RESPONSE_KIND_A2A_STREAM_EVENT,
            E2A_RESPONSE_KIND_CRON,
            E2A_RESPONSE_KIND_PLAN_APPROVAL_REQUIRED,
            E2A_RESPONSE_KIND_EXT);

    /** a2a.stream_event.body.branch values (A2A StreamResponse oneof, snake_case JSON keys). */
    public static final List<String> E2A_A2A_STREAM_BRANCHES = List.of(
            "task",
            "message",
            "status_update",
            "artifact_update");

    /** Client → Agent JSON-RPC method names. */
    public static final List<String> ACP_CLIENT_TO_AGENT_METHODS = List.of(
            "initialize",
            "authenticate",
            "session/new",
            "session/load",
            "session/list",
            "session/set_mode",
            "session/set_config_option",
            "session/prompt",
            "session/set_model",
            "session/fork",
            "session/resume",
            "session/close",
            "logout");

    /** Agent → Client JSON-RPC method names (downstream events / bridge use). */
    public static final List<String> ACP_AGENT_TO_CLIENT_METHODS = List.of(
            "session/update",
            "session/request_permission",
            "fs/read_text_file",
            "fs/write_text_file",
            "terminal/create",
            "terminal/output",
            "terminal/release",
            "terminal/wait_for_exit",
            "terminal/kill",
            "session/elicitation");

    /** ACP notification names. */
    public static final List<String> ACP_NOTIFICATION_NAMES = List.of(
            "session/cancel",
            "session/update",
            "session/elicitation/complete");

    /** AgentServer → Gateway WebSocket: legacy agent-response JSON stashed in E2AResponse.metadata on encode failure. */
    public static final String E2A_WIRE_LEGACY_AGENT_RESPONSE_KEY = "_e2a_wire_legacy_agent_response";

    /** Legacy agent-chunk JSON stashed in E2AResponse.metadata on encode failure. */
    public static final String E2A_WIRE_LEGACY_AGENT_CHUNK_KEY = "_e2a_wire_legacy_agent_chunk";

    /** AgentServer send_push marker (shares the WebSocket with RPC responses). */
    public static final String E2A_WIRE_SERVER_PUSH_KEY = "_jiuwenswarm_server_push";

    /** Gateway internal disconnect-cancel source; must not be generated by channel/user metadata. */
    public static final String E2A_INTERNAL_CANCEL_SOURCE_KEY = "_jiuwenswarm_cancel_source";

    /** Cancel source value for client-disconnect. */
    public static final String E2A_CANCEL_SOURCE_CLIENT_DISCONNECT = "client_disconnect";

    /** Wire-internal metadata keys (must not leak into business {@code Message.metadata}). */
    public static final Set<String> E2A_WIRE_INTERNAL_METADATA_KEYS = Set.of(
            E2A_INTERNAL_CANCEL_SOURCE_KEY,
            E2A_WIRE_SERVER_PUSH_KEY,
            E2A_WIRE_LEGACY_AGENT_CHUNK_KEY,
            E2A_WIRE_LEGACY_AGENT_RESPONSE_KEY);

    /** session/update SessionUpdate.sessionUpdate values. */
    public static final List<String> ACP_SESSION_UPDATE_KINDS = List.of(
            "user_message_chunk",
            "agent_message_chunk",
            "agent_thought_chunk",
            "tool_call",
            "tool_call_update",
            "todo_update",
            "plan",
            "available_commands_update",
            "current_mode_update",
            "config_option_update",
            "session_info_update",
            "usage_update");
}
