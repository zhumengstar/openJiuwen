/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025-2026. All rights reserved.
 */

package com.openjiuwen.swarm.common.hooks;

import com.openjiuwen.swarm.common.SensitiveDataFilter;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Complete result contract shared by command hooks, prompt hooks, Gateway lifecycle hooks, and Agent rails.
 *
 * <p>The first seven properties retain the Python 0.2.5 protocol. The execution metadata is additive and lets the
 * Java host enforce bounded process execution without losing structured output while crossing runtime callbacks.
 * Diagnostics and captured process output are sanitized before being exposed by this object.
 *
 * @since 0.2.5
 */
public class HookResult {
    /** Successful hook execution. */
    public static final String SUCCESS = "success";
    /** Hook decision that stops the intercepted operation. */
    public static final String BLOCKING = "blocking";
    /** Advisory hook failure that does not stop the intercepted operation. */
    public static final String NON_BLOCKING_ERROR = "non_blocking_error";
    /** Allow decision. */
    public static final String DECISION_ALLOW = "allow";
    /** Block decision. */
    public static final String DECISION_BLOCK = "block";
    /** Approve decision. */
    public static final String DECISION_APPROVE = "approve";
    /** Reserved modified-input key used to replace the tool name. */
    public static final String TOOL_NAME_OVERRIDE_KEY = "_tool_name";

    private String outcome = SUCCESS;
    private String error = "";
    private boolean showToModel;
    private String decision = "";
    private String reason = "";
    private Map<String, Object> modifiedInput;
    private String additionalContext = "";
    private Map<String, Object> structuredOutput = Map.of();
    private String stdout = "";
    private String stderr = "";
    private String userVisibleText = "";
    private String diagnostic = "";
    private Integer exitCode;
    private boolean timedOut;
    private boolean cancelled;
    private boolean outputTruncated;

    /** Create the default successful result. */
    public HookResult() {
    }

    /**
     * Create a result with an outcome and error.
     *
     * @param outcome result outcome
     * @param error sanitized error text
     */
    public HookResult(String outcome, String error) {
        this.outcome = outcome == null ? SUCCESS : outcome;
        this.error = sanitize(error);
    }

    /** @return an empty successful result */
    public static HookResult success() {
        return new HookResult();
    }

    /**
     * @param additionalContext model-visible context
     * @return successful result with context
     */
    public static HookResult success(String additionalContext) {
        HookResult result = new HookResult();
        result.setAdditionalContext(additionalContext);
        return result;
    }

    /**
     * @param reason blocking reason
     * @return blocking result
     */
    public static HookResult blocking(String reason) {
        HookResult result = new HookResult(BLOCKING, reason);
        result.setDecision(DECISION_BLOCK);
        result.setReason(reason);
        result.setShowToModel(true);
        result.setUserVisibleText(reason);
        return result;
    }

    /**
     * @param error advisory failure text
     * @return non-blocking error result
     */
    public static HookResult nonBlockingError(String error) {
        return new HookResult(NON_BLOCKING_ERROR, error);
    }

    /**
     * Create a result from a protocol decision.
     *
     * @param decision allow, block, or approve
     * @param modifiedInput optional rewritten tool input
     * @param additionalContext optional model context
     * @return populated result
     */
    public static HookResult fromDecision(String decision, Map<String, Object> modifiedInput,
            String additionalContext) {
        HookResult result = DECISION_BLOCK.equals(decision) ? blocking(additionalContext) : success(additionalContext);
        result.setDecision(decision);
        result.setModifiedInput(modifiedInput);
        return result;
    }

    /** @return result outcome */
    public String getOutcome() {
        return outcome;
    }

    /** @param outcome result outcome */
    public void setOutcome(String outcome) {
        this.outcome = outcome == null ? SUCCESS : outcome;
    }

    /** @return sanitized error */
    public String getError() {
        return error;
    }

    /** @param error raw error to sanitize */
    public void setError(String error) {
        this.error = sanitize(error);
    }

    /** @return whether the error is intended for model context */
    public boolean isShowToModel() {
        return showToModel;
    }

    /** @param showToModel model visibility */
    public void setShowToModel(boolean showToModel) {
        this.showToModel = showToModel;
    }

    /** @return normalized wire decision */
    public String getDecision() {
        return decision;
    }

    /** @param decision wire decision */
    public void setDecision(String decision) {
        this.decision = decision == null ? "" : decision;
    }

    /** @return sanitized decision reason */
    public String getReason() {
        return reason;
    }

    /** @param reason raw reason to sanitize */
    public void setReason(String reason) {
        this.reason = sanitize(reason);
    }

    /** @return immutable rewritten input, or null */
    public Map<String, Object> getModifiedInput() {
        return modifiedInput == null ? null : Collections.unmodifiableMap(modifiedInput);
    }

    /** @param modifiedInput rewritten input, defensively copied */
    public void setModifiedInput(Map<String, Object> modifiedInput) {
        this.modifiedInput = modifiedInput == null ? null : new LinkedHashMap<>(modifiedInput);
    }

    /** @return additional model context */
    public String getAdditionalContext() {
        return additionalContext;
    }

    /** @param additionalContext model context */
    public void setAdditionalContext(String additionalContext) {
        this.additionalContext = sanitize(additionalContext);
    }

    /** @return immutable sanitized structured stdout */
    public Map<String, Object> getStructuredOutput() {
        return structuredOutput;
    }

    /** @param structuredOutput parsed stdout object */
    @SuppressWarnings("unchecked")
    public void setStructuredOutput(Map<String, Object> structuredOutput) {
        if (structuredOutput == null) {
            this.structuredOutput = Map.of();
            return;
        }
        Object sanitized = SensitiveDataFilter.sanitizeValue(structuredOutput);
        this.structuredOutput = Collections.unmodifiableMap(new LinkedHashMap<>((Map<String, Object>) sanitized));
    }

    /** @return bounded sanitized stdout */
    public String getStdout() {
        return stdout;
    }

    /** @param stdout raw stdout */
    public void setStdout(String stdout) {
        this.stdout = sanitize(stdout);
    }

    /** @return bounded sanitized stderr */
    public String getStderr() {
        return stderr;
    }

    /** @param stderr raw stderr */
    public void setStderr(String stderr) {
        this.stderr = sanitize(stderr);
    }

    /** @return sanitized user-visible text */
    public String getUserVisibleText() {
        return userVisibleText;
    }

    /** @param userVisibleText raw user-visible text */
    public void setUserVisibleText(String userVisibleText) {
        this.userVisibleText = sanitize(userVisibleText);
    }

    /** @return redacted diagnostic */
    public String getDiagnostic() {
        return diagnostic;
    }

    /** @param diagnostic raw diagnostic */
    public void setDiagnostic(String diagnostic) {
        this.diagnostic = sanitize(diagnostic);
    }

    /** @return process exit code, or null when no process completed */
    public Integer getExitCode() {
        return exitCode;
    }

    /** @param exitCode process exit code */
    public void setExitCode(Integer exitCode) {
        this.exitCode = exitCode;
    }

    /** @return whether execution timed out */
    public boolean isTimedOut() {
        return timedOut;
    }

    /** @param timedOut timeout state */
    public void setTimedOut(boolean timedOut) {
        this.timedOut = timedOut;
    }

    /** @return whether execution was cancelled */
    public boolean isCancelled() {
        return cancelled;
    }

    /** @param cancelled cancellation state */
    public void setCancelled(boolean cancelled) {
        this.cancelled = cancelled;
    }

    /** @return whether stdout or stderr exceeded the capture limit */
    public boolean isOutputTruncated() {
        return outputTruncated;
    }

    /** @param outputTruncated truncation state */
    public void setOutputTruncated(boolean outputTruncated) {
        this.outputTruncated = outputTruncated;
    }

    /** @return whether this result stops the intercepted operation */
    public boolean isBlocking() {
        return BLOCKING.equals(outcome);
    }

    /** @return rewritten tool name, or null */
    public String getOverriddenToolName() {
        if (modifiedInput == null || modifiedInput.get(TOOL_NAME_OVERRIDE_KEY) == null) {
            return null;
        }
        return String.valueOf(modifiedInput.get(TOOL_NAME_OVERRIDE_KEY));
    }

    /**
     * Convert this result to the stable runtime callback payload without exposing unsanitized process data.
     *
     * @return immutable protocol map
     */
    public Map<String, Object> toProtocolMap() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("outcome", outcome);
        result.put("decision", decision);
        result.put("reason", reason);
        result.put("error", error);
        result.put("show_to_model", showToModel);
        result.put("modified_input", modifiedInput == null ? Map.of()
                : SensitiveDataFilter.sanitizeValue(new LinkedHashMap<>(modifiedInput)));
        result.put("additional_context", additionalContext);
        result.put("structured_output", structuredOutput);
        result.put("stdout", stdout);
        result.put("stderr", stderr);
        result.put("user_visible_text", userVisibleText);
        result.put("diagnostic", diagnostic);
        result.put("exit_code", exitCode);
        result.put("timed_out", timedOut);
        result.put("cancelled", cancelled);
        result.put("output_truncated", outputTruncated);
        return Collections.unmodifiableMap(result);
    }

    private static String sanitize(String value) {
        return value == null ? "" : SensitiveDataFilter.sanitize(value);
    }
}
