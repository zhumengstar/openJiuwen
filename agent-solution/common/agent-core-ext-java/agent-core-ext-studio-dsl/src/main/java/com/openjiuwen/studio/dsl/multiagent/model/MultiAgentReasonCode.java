/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.model;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.common.exception.ErrorHelper;
import com.openjiuwen.core.common.exception.StatusCode;

import java.util.Locale;
import java.util.regex.Matcher;

/**
 * FEAT-031 §5 distinguishable multi-agent failure reasons (L2 D11).
 *
 * <p>The Python oracle raises {@code JiuWenBaseException} with {@code StatusCode.MULTI_AGENT_*}
 * codes 103200-103303 (plus 104008 for the stream-frame timeout). This slice must not modify
 * {@code agent-core-java} {@link StatusCode}, so the fine-grained reasons are carried here while
 * every thrown {@link BaseError} surfaces as {@link StatusCode#AGENT_GROUP_EXECUTION_ERROR}
 * (132002) with {@code reason_code} / {@code reason_code_value} params attached, keeping all
 * surfaces distinguishable without touching core. Three members ({@link #MAX_AGENT_CALLS_EXCEEDED},
 * {@link #AGENT_DISPATCH_FAILED}, {@link #MESSAGE_PROCESSING_FAILED}) carry code 0: they are
 * acceptance-contract payload {@code reason} discriminators with no Python-parity numeric code
 * (the 1032xx range is fully mapped), and are never used as {@link #reasonCode()} surfaces.</p>
 *
 * @since 0.1.1
 */
public enum MultiAgentReasonCode {
    /**
     * * * 103200 — runner started twice (Python {@code MULTI_AGENT_RUNNER_ALREADY_STARTED}).
     */
    MULTI_AGENT_RUNNER_ALREADY_STARTED(103200, "Runner is already started"),

    /**
     * * * 103201 — dispatch target member missing (Python {@code MULTI_AGENT_TARGET_MEMBER_NOT_FOUND}).
     */
    MULTI_AGENT_TARGET_MEMBER_NOT_FOUND(103201, "Target member not found: {}"),

    /**
     * * * 103202 — message suspended awaiting user input (Python {@code MULTI_AGENT_MESSAGE_SUSPENDED}).
     */
    MULTI_AGENT_MESSAGE_SUSPENDED(103202, "Message suspended, waiting for user input: {}"),

    /**
     * * * 103203 — processing interrupted (Python {@code MULTI_AGENT_PROCESSING_INTERRUPTED}).
     */
    MULTI_AGENT_PROCESSING_INTERRUPTED(103203, "Processing interrupted: {}"),

    /**
     * * * 103204 — runner not running (Python {@code MULTI_AGENT_RUNNER_NOT_RUNNING}).
     */
    MULTI_AGENT_RUNNER_NOT_RUNNING(103204, "Runner not running: {}"),

    /**
     * * * 103205 — runner not started (Python {@code MULTI_AGENT_RUNNER_NOT_STARTED}).
     */
    MULTI_AGENT_RUNNER_NOT_STARTED(103205, "Runner not started: {}"),

    /**
     * * * 103231 — run-space loop failure (Python {@code MULTI_AGENT_RUN_SPACE_EXECUTION_ERROR}).
     */
    MULTI_AGENT_RUN_SPACE_EXECUTION_ERROR(103231, "AgentRunSpace execution error: {}"),

    /**
     * * * 103232 — queue shutdown failure (Python {@code MULTI_AGENT_RUN_SPACE_SHUTDOWN_QUEUE_ERROR}).
     */
    MULTI_AGENT_RUN_SPACE_SHUTDOWN_QUEUE_ERROR(103232, "Failed to shutdown message queue: {}"),

    /**
     * * * 103233 — pump task stop failure (Python {@code MULTI_AGENT_RUN_SPACE_STOP_TASK_ERROR}).
     */
    MULTI_AGENT_RUN_SPACE_STOP_TASK_ERROR(103233, "Failed to stop run task: {}"),

    /**
     * * * 103234 — stop-when-idle failure (Python {@code MULTI_AGENT_RUN_SPACE_STOP_IDLE_ERROR}).
     */
    MULTI_AGENT_RUN_SPACE_STOP_IDLE_ERROR(103234, "Failed to stop when idle: {}"),

    /**
     * * * 103235 — stop condition check failure (Python {@code MULTI_AGENT_RUN_SPACE_CHECK_CONDITION_ERROR}).
     */
    MULTI_AGENT_RUN_SPACE_CHECK_CONDITION_ERROR(103235, "Failed to check stop condition: {}"),

    /**
     * * * 103236 — stop-when failure (Python {@code MULTI_AGENT_RUN_SPACE_EXECUTE_STOP_WHEN_ERROR}).
     */
    MULTI_AGENT_RUN_SPACE_EXECUTE_STOP_WHEN_ERROR(103236, "Failed to execute stop_when: {}"),

    /**
     * * * 103261 — member message processing failure (Python {@code MULTI_AGENT_MEMBER_PROCESS_MESSAGE_ERROR}).
     */
    MULTI_AGENT_MEMBER_PROCESS_MESSAGE_ERROR(103261, "Failed to process message in member {}: {}"),

    /**
     * * * 103262 — member processing failure (Python {@code MULTI_AGENT_MEMBER_PROCESSING_ERROR}).
     */
    MULTI_AGENT_MEMBER_PROCESSING_ERROR(103262, "Error occurred while processing message: {}"),

    /**
     * * * 103291 — message not processing (Python {@code MULTI_AGENT_MESSAGE_NOT_PROCESSING}).
     */
    MULTI_AGENT_MESSAGE_NOT_PROCESSING(103291, "Message {} is not currently being processed"),

    /**
     * * * 103300 — agent group started twice (Python {@code MULTI_AGENT_GROUP_ALREADY_STARTED}).
     */
    MULTI_AGENT_GROUP_ALREADY_STARTED(103300, "Agent group already running"),

    /**
     * * * 103301 — agent group not initialized (Python {@code MULTI_AGENT_GROUP_NOT_INITIALIZED}).
     */
    MULTI_AGENT_GROUP_NOT_INITIALIZED(103301, "AgentGroup is not running or not properly initialized"),

    /**
     * * * 103302 — agent group execution failure (Python {@code MULTI_AGENT_GROUP_EXECUTE_ERROR}).
     */
    MULTI_AGENT_GROUP_EXECUTE_ERROR(103302, "An error occurred during executing agent group, details: {}"),

    /**
     * * * 103303 — member registration failure
     * (Python {@code MULTI_AGENT_GROUP_AGENT_REGISTRATION_ERROR}).
     */
    MULTI_AGENT_GROUP_AGENT_REGISTRATION_ERROR(103303, "Failed to register agents in group, reason: {}"),

    /**
     * * * no parity code — max-agent-calls overrun payload discriminator. The acceptance
     * contract pins the stream payload {@code reason} field to exactly
     * {@code MAX_AGENT_CALLS_EXCEEDED}; the Python {@code StatusCode} range 103200-103303 is
     * fully parity-mapped above, so this member carries code 0 as a sentinel meaning "payload
     * reason only, no numeric code". {@code code} in the error frame stays 103302.
     */
    MAX_AGENT_CALLS_EXCEEDED(0, "Reached maximum agent calls limit: {}"),

    /**
     * * * no parity code — member dispatch failure payload discriminator (acceptance contract
     * {@code reason=AGENT_DISPATCH_FAILED}); code 0 sentinel, see
     * {@link #MAX_AGENT_CALLS_EXCEEDED}.
     */
    AGENT_DISPATCH_FAILED(0, "Failed to dispatch message to member: {}"),

    /**
     * * * no parity code — member message iteration/processing failure payload discriminator
     * (acceptance contract {@code reason=MESSAGE_PROCESSING_FAILED}); code 0 sentinel, see
     * {@link #MAX_AGENT_CALLS_EXCEEDED}.
     */
    MESSAGE_PROCESSING_FAILED(0, "Failed to process message in member: {}"),

    /**
     * * * 104008 — stream frame timeout. Python raises {@code StatusCode.EXECUTOR_STREAM_DATA_ERROR}
     * (104008) which does not exist in {@code agent-core-java}; the parity reason is carried here.
     */
    STREAM_FRAME_TIMEOUT(104008, "StreamHandler get stream data time out");

    private final int code;
    private final String messageTemplate;

    MultiAgentReasonCode(int code, String messageTemplate) {
        this.code = code;
        this.messageTemplate = messageTemplate;
    }

    /**
     * reasonCode.
     *
     * @return int code mirroring the Python {@code MULTI_AGENT_*} value
     * @since 0.1.1
     */
    public int reasonCode() {
        return code;
    }

    /**
     * messageTemplate.
     *
     * @return Python-parity message template
     * @since 0.1.1
     */
    public String messageTemplate() {
        return messageTemplate;
    }

    /**
     * Renders the reason message by substituting {@code detail} into the template's
     * {@code {}} slot (appending after a colon when the template has no slot). The detail is
     * regex-escaped, so diagnostics containing {@code $} or {@code \} (e.g. a lambda class name
     * like {@code Foo$$Lambda$123/0x...}) cannot corrupt the template or raise a replacement
     * error.
     *
     * @param detail diagnostic detail, may be null
     * @return rendered message
     * @since 0.1.1
     */
    public String format(String detail) {
        if (messageTemplate.contains("{}")) {
            return messageTemplate.replaceFirst("\\{\\}",
                    Matcher.quoteReplacement(detail == null ? "" : detail));
        }
        return detail == null || detail.isBlank() ? messageTemplate : messageTemplate + ": " + detail;
    }

    /**
     * Builds the module failure surface: {@link StatusCode#AGENT_GROUP_EXECUTION_ERROR} (132002)
     * with the rendered message plus {@code reason_code} / {@code reason_code_value} params (D11).
     *
     * @param detail diagnostic detail, may be null
     * @return throwable {@link BaseError}
     * @since 0.1.1
     */
    public BaseError buildError(String detail) {
        String message = format(detail);
        return ErrorHelper.buildError(StatusCode.AGENT_GROUP_EXECUTION_ERROR, "error_msg", message,
                "reason_code", name(), "reason_code_value", String.valueOf(code));
    }

    /**
     * Builds a lowercase snake_case rendering of this reason, useful for stream payloads.
     *
     * @return snake_case reason name
     * @since 0.1.1
     */
    public String snakeName() {
        return name().toLowerCase(Locale.ROOT);
    }
}
