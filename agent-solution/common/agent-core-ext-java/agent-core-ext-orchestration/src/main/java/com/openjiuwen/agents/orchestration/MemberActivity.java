/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agents.reactrails.toolkit.CancellationRail;
import com.openjiuwen.agents.toolguardrail.SecretArgsMasking;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * One member run (a blueprint step or a delegated task) as seen from outside the member: the input it received, the
 * messages delivered with that input, each tool call with its arguments and result, and how the run ended.
 *
 * <p>Filled by the scheduler (start / end) and by {@link MemberActivityRail} on the member agent (tool calls, model
 * replies). Every change is also reported to a {@link Listener} as a progress event; event payloads use the field
 * names of the original DA {@code workflow_agent_*} events ({@code agentId, role, task, toolName, input, output,
 * content, status, duration}). Arguments are copied with secret-like keys masked and reserved {@code __} keys
 * removed. Everything kept is truncated (limits below), and at most {@link #MAX_TOOL_STEPS} tool calls are kept per
 * run (later calls are only counted). Thread-safe.</p>
 *
 * @since 0.1.3
 */
public final class MemberActivity {
    /** Status before the member starts. */
    public static final String STATUS_PENDING = "pending";

    /** Status while the member runs. */
    public static final String STATUS_RUNNING = "running";

    /** The member returned an output. */
    public static final String STATUS_COMPLETED = "completed";

    /** The member ended without an output (exception). */
    public static final String STATUS_FAILED = "failed";

    /** The member stopped because its caller was cancelled. */
    public static final String STATUS_CANCELLED = "cancelled";

    /** The step was planned but skipped by its condition. */
    public static final String STATUS_SKIPPED = "skipped";

    // Truncation limits in chars (MAX_* are counts). Unprefixed ones bound what the transcript keeps of the input, each
    // delivered message, tool arguments (JSON), tool results and the output; EVENT_* bound the same texts in progress
    // events (tool arguments whose JSON exceeds EVENT_ARGS_CHARS are sent as a preview only).
    static final int INPUT_CHARS = 4000;
    static final int EVENT_TASK_CHARS = 2000;
    static final int MESSAGE_CHARS = 500;
    static final int ARGS_CHARS = 600;
    static final int RESULT_CHARS = 600;
    static final int MAX_TOOL_STEPS = 50;
    static final int EVENT_ARG_VALUE_CHARS = 200;
    static final int EVENT_RESULT_CHARS = 500;

    private static final int MAX_MESSAGES = 20;
    private static final int OUTPUT_CHARS = 1500;
    private static final int EVENT_ARGS_CHARS = 1000;
    private static final int EVENT_CHUNK_CHARS = 500;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final String stepId;
    private final String memberId;
    private final String role;
    private final Listener listener;
    private final List<ToolStep> toolSteps = new ArrayList<>();
    private final List<ToolStep> openSteps = new ArrayList<>();
    private final List<String> messages = new ArrayList<>();
    private String status = STATUS_PENDING;
    private String input = "";
    private int inputChars;
    private int messageCount;
    private long startedAt;
    private long finishedAt;
    private int toolCallCount;
    private int modelCalls;
    private String outputPreview = "";
    private int outputChars;
    private String error;

    /**
     * Creates the record of one member run.
     *
     * @param stepId blueprint step id (null for a delegated task)
     * @param memberId member id
     * @param role role label shown to users (blank: member id)
     * @param listener progress listener (null: none)
     */
    public MemberActivity(final String stepId, final String memberId, final String role, final Listener listener) {
        this.stepId = stepId;
        this.memberId = Objects.requireNonNull(memberId, "memberId");
        this.role = role == null || role.isBlank() ? memberId : role;
        this.listener = listener == null ? (activity, kind, payload) -> { } : listener;
    }

    /** Kinds of progress events. */
    public enum Kind {
        /** The member started; payload: agentId, role, stepId, task, messageCount. */
        START,
        /** The member called a tool; payload: agentId, toolName, input, seq, callId. */
        TOOL_CALL,
        /** A tool call returned; payload: agentId, toolName, output, status, seq, durationMs. */
        TOOL_RESULT,
        /** The member's model replied with text; payload: agentId, content. */
        CHUNK,
        /** The member ended; payload: agentId, role, status, duration, toolCallCount, outputChars, error. */
        COMPLETE
    }

    /** Receives progress events (called outside the record's lock, on the member's threads). */
    @FunctionalInterface
    public interface Listener {
        /**
         * One progress event.
         *
         * @param activity the member run
         * @param kind event kind
         * @param payload event payload (a fresh mutable map owned by the listener)
         */
        void onActivity(MemberActivity activity, Kind kind, Map<String, Object> payload);
    }

    /**
     * Runs a member body and records its start and outcome (an exception leaves the run failed).
     *
     * @param memberInput full input the member receives
     * @param delivered messages delivered with the input
     * @param body member execution
     * @return member output
     */
    public String record(final String memberInput, final List<String> delivered, final Supplier<String> body) {
        begin(memberInput, delivered);
        String output = null;
        try {
            output = body.get();
            return output;
        } finally {
            finish(output);
        }
    }

    /**
     * The member starts with this input.
     *
     * @param memberInput full input the member receives
     * @param delivered messages delivered with the input (may be null)
     */
    public void begin(final String memberInput, final List<String> delivered) {
        String text = memberInput == null ? "" : memberInput;
        List<String> received = delivered == null ? List.of() : delivered;
        emit(Kind.START, () -> {
            input = clip(text, INPUT_CHARS);
            inputChars = text.length();
            messageCount = received.size();
            messages.clear();
            received.stream().limit(MAX_MESSAGES).forEach(message -> messages.add(clip(message, MESSAGE_CHARS)));
            status = STATUS_RUNNING;
            startedAt = System.currentTimeMillis();
            Map<String, Object> payload = basePayload();
            payload.put("role", role);
            if (stepId != null) {
                payload.put("stepId", stepId);
            }
            payload.put("task", clip(text, EVENT_TASK_CHARS));
            payload.put("messageCount", messageCount);
            return Optional.of(payload);
        });
    }

    /**
     * The member called a tool.
     *
     * @param callId tool call id (may be null)
     * @param toolName tool name
     * @param args arguments (JSON text or map)
     */
    public void toolStarted(final String callId, final String toolName, final Object args) {
        Object view = argsView(args);
        emit(Kind.TOOL_CALL, () -> {
            toolCallCount++;
            ToolStep step = new ToolStep(toolCallCount, callId, String.valueOf(toolName), clip(json(view), ARGS_CHARS));
            openSteps.add(step);
            if (toolSteps.size() < MAX_TOOL_STEPS) {
                toolSteps.add(step);
            }
            Map<String, Object> payload = basePayload();
            payload.put("toolName", step.tool);
            payload.put("input", eventArgs(view));
            payload.put("seq", step.seq);
            if (callId != null) {
                payload.put("callId", callId);
            }
            return Optional.of(payload);
        });
    }

    /**
     * A tool call returned (unknown calls are ignored).
     *
     * @param callId tool call id (may be null: matched by tool name)
     * @param toolName tool name
     * @param isError whether the call failed
     * @param resultText result or error text
     */
    public void toolFinished(final String callId, final String toolName, final boolean isError,
            final String resultText) {
        String text = SecretArgsMasking.maskText(resultText == null ? "" : resultText);
        emit(Kind.TOOL_RESULT, () -> takeOpen(callId, toolName).map(step -> {
            step.finish(isError, clip(text, RESULT_CHARS));
            Map<String, Object> payload = basePayload();
            payload.put("toolName", step.tool);
            payload.put("output", clip(text, EVENT_RESULT_CHARS));
            payload.put("status", step.status);
            payload.put("seq", step.seq);
            payload.put("durationMs", step.durationMs);
            return payload;
        }));
    }

    /**
     * The member's model replied.
     *
     * @param text reply text (blank: counted only)
     */
    public void modelResponded(final String text) {
        emit(Kind.CHUNK, () -> {
            modelCalls++;
            if (text == null || text.isBlank()) {
                return Optional.empty();
            }
            Map<String, Object> payload = basePayload();
            payload.put("content", clip(text.strip(), EVENT_CHUNK_CHARS));
            return Optional.of(payload);
        });
    }

    /**
     * The member ended (only the first end counts).
     *
     * @param output member output (null: ended by an exception)
     */
    public void finish(final String output) {
        emit(Kind.COMPLETE, () -> {
            if (isTerminal()) {
                return Optional.empty();
            }
            String text = output == null ? "" : output;
            if (output == null) {
                status = STATUS_FAILED;
                error = error == null ? "member run ended without output" : error;
            } else {
                status = CancellationRail.CANCELLED_OUTPUT.equals(text) ? STATUS_CANCELLED : STATUS_COMPLETED;
            }
            outputPreview = clip(text, OUTPUT_CHARS);
            outputChars = text.length();
            return Optional.of(endPayload());
        });
    }

    /**
     * The member run failed with this message (a run already ended as failed only takes the message).
     *
     * @param message failure text
     */
    public void fail(final String message) {
        synchronized (this) {
            if (STATUS_FAILED.equals(status) || !isTerminal()) {
                error = message;
            }
        }
        finish(null);
    }

    /**
     * The step was skipped (its condition was not met).
     *
     * @param reason skip reason
     */
    public void skip(final String reason) {
        emit(Kind.COMPLETE, () -> {
            if (isTerminal()) {
                return Optional.empty();
            }
            status = STATUS_SKIPPED;
            error = reason;
            return Optional.of(endPayload());
        });
    }

    /**
     * Full record for transcripts: summary plus input, delivered messages, tool calls and output preview.
     *
     * @return snapshot (snake_case keys)
     */
    public synchronized Map<String, Object> snapshot() {
        Map<String, Object> view = summary();
        view.put("input", input);
        if (inputChars > input.length()) {
            view.put("input_chars", inputChars);
        }
        view.put("messages_received", List.copyOf(messages));
        view.put("model_calls", modelCalls);
        List<Map<String, Object>> calls = new ArrayList<>();
        toolSteps.forEach(step -> calls.add(step.toMap()));
        view.put("tool_calls", calls);
        if (toolCallCount > toolSteps.size()) {
            view.put("tool_calls_not_listed", toolCallCount - toolSteps.size());
        }
        view.put("output_preview", outputPreview);
        view.put("output_chars", outputChars);
        return view;
    }

    /**
     * Compact view: who, state, timing and counts.
     *
     * @return summary (snake_case keys)
     */
    public synchronized Map<String, Object> summary() {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("member_id", memberId);
        if (stepId != null) {
            view.put("step_id", stepId);
        }
        view.put("role", role);
        view.put("status", status);
        if (startedAt > 0) {
            view.put("started_at", Instant.ofEpochMilli(startedAt).toString());
            view.put("duration_ms", (finishedAt > 0 ? finishedAt : System.currentTimeMillis()) - startedAt);
        }
        view.put("message_count", messageCount);
        view.put("tool_call_count", toolCallCount);
        if (!toolSteps.isEmpty()) {
            view.put("last_tool", toolSteps.get(toolSteps.size() - 1).tool);
        }
        if (error != null) {
            view.put("error", error);
        }
        return view;
    }

    /**
     * Member id.
     *
     * @return member id
     */
    public String memberId() {
        return memberId;
    }

    /**
     * Current status.
     *
     * @return pending / running / completed / failed / cancelled / skipped
     */
    public synchronized String status() {
        return status;
    }

    /**
     * Truncates text to a length, marking the cut.
     *
     * @param text text (null: empty)
     * @param max kept chars
     * @return text, or its first {@code max} chars plus a marker with the dropped count
     */
    public static String clip(final String text, final int max) {
        if (text == null) {
            return "";
        }
        if (text.length() <= max) {
            return text;
        }
        int end = Character.isHighSurrogate(text.charAt(max - 1)) ? max - 1 : max;
        return text.substring(0, end) + "…[truncated " + (text.length() - end) + " chars]";
    }

    // changes the record under its lock, then calls the listener outside the lock
    private void emit(final Kind kind, final Supplier<Optional<Map<String, Object>>> update) {
        Optional<Map<String, Object>> payload;
        synchronized (this) {
            payload = update.get();
        }
        payload.ifPresent(event -> listener.onActivity(this, kind, event));
    }

    private boolean isTerminal() {
        return !STATUS_PENDING.equals(status) && !STATUS_RUNNING.equals(status);
    }

    private Map<String, Object> basePayload() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("agentId", memberId);
        return payload;
    }

    private Map<String, Object> endPayload() {
        finishedAt = System.currentTimeMillis();
        for (ToolStep step : openSteps) {
            step.finish(true, "(no result: the member run ended first)");
        }
        openSteps.clear();
        Map<String, Object> payload = basePayload();
        payload.put("role", role);
        payload.put("status", status);
        payload.put("duration", startedAt > 0 ? finishedAt - startedAt : 0L);
        payload.put("toolCallCount", toolCallCount);
        payload.put("outputChars", outputChars);
        if (error != null) {
            payload.put("error", error);
        }
        return payload;
    }

    private Optional<ToolStep> takeOpen(final String callId, final String toolName) {
        for (int i = 0; i < openSteps.size(); i++) {
            ToolStep step = openSteps.get(i);
            boolean isMatch = callId != null && step.callId != null ? callId.equals(step.callId)
                    : step.tool.equals(String.valueOf(toolName));
            if (isMatch) {
                return Optional.of(openSteps.remove(i));
            }
        }
        return Optional.empty();
    }

    // arguments as shown to users: JSON text parsed, secret-like keys masked,
    // reserved "__" keys (session, tenant) dropped
    private static Object argsView(final Object args) {
        Object parsed = args;
        if (args instanceof String text && text.trim().startsWith("{")) {
            try {
                parsed = JSON.readValue(text, new TypeReference<Map<String, Object>>() {
                });
            } catch (JsonProcessingException ex) {
                parsed = text;
            }
        }
        Object masked = SecretArgsMasking.maskArgs(parsed);
        if (masked instanceof Map<?, ?> map) {
            Map<String, Object> visible = new LinkedHashMap<>();
            map.forEach((key, value) -> {
                if (!String.valueOf(key).startsWith("__")) {
                    visible.put(String.valueOf(key), value);
                }
            });
            return visible;
        }
        return masked;
    }

    private static Map<String, Object> eventArgs(final Object view) {
        if (!(view instanceof Map<?, ?> map)) {
            return Map.of("value", clip(String.valueOf(view), EVENT_ARG_VALUE_CHARS));
        }
        Map<String, Object> shown = new LinkedHashMap<>();
        map.forEach((key, value) -> shown.put(String.valueOf(key),
                value instanceof String text ? clip(text, EVENT_ARG_VALUE_CHARS) : value));
        String text = json(shown);
        return text.length() <= EVENT_ARGS_CHARS ? shown : new LinkedHashMap<>(Map.of("preview",
                clip(text, EVENT_ARGS_CHARS)));
    }

    private static String json(final Object value) {
        if (value instanceof String text) {
            return text;
        }
        try {
            return JSON.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            return String.valueOf(value);
        }
    }

    /** One tool call of the member. */
    private static final class ToolStep {
        private final int seq;
        private final String callId;
        private final String tool;
        private final String args;
        private final long startedAt = System.currentTimeMillis();
        private String status = STATUS_RUNNING;
        private String result = "";
        private long durationMs;

        ToolStep(final int seq, final String callId, final String tool, final String args) {
            this.seq = seq;
            this.callId = callId;
            this.tool = tool;
            this.args = args;
        }

        void finish(final boolean isError, final String text) {
            status = isError ? "error" : STATUS_COMPLETED;
            result = text;
            durationMs = System.currentTimeMillis() - startedAt;
        }

        Map<String, Object> toMap() {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("seq", seq);
            view.put("tool", tool);
            view.put("args", args);
            view.put("status", status);
            view.put("result", result);
            view.put("duration_ms", durationMs);
            return view;
        }
    }
}
