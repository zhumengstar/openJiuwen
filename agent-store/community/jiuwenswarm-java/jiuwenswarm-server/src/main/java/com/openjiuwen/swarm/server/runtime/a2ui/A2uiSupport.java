/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.a2ui;

import com.openjiuwen.swarm.server.runtime.a2ui.A2uiTypes.A2uiExample;
import com.openjiuwen.swarm.server.runtime.a2ui.A2uiTypes.A2uiResponsePart;
import com.openjiuwen.swarm.server.runtime.a2ui.A2uiTypes.A2uiValidationResult;
import com.openjiuwen.swarm.server.runtime.a2ui.runtime.A2uiResponseFinalization;
import com.openjiuwen.swarm.server.runtime.a2ui.runtime.A2uiRuntimeFinalizer;

import java.util.concurrent.CompletableFuture;

/**
 * Compatibility facade for the modular A2UI feature package.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/a2ui/support.py}. New code
 * should import from the focused modules directly; this facade
 * re-exports the public surface so older internal tests keep
 * working without changes.</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Re-exports the full {@code __all__} list from Python's
 *       {@code support.py} (constants, types, spec, formatter
 *       helpers, validator helpers, prompt builders).</li>
 *   <li>{@code A2UI_ACTIVE_PROTOCOL_VERSION} and
 *       {@code A2UI_CLIENT_EVENT_TYPE} are now constants on
 *       {@link A2uiProtocolSpec}.</li>
 *   <li>{@code A2UI_OPEN_TAG} / {@code A2UI_CLOSE_TAG} are
 *       constants on {@link A2uiParser}.</li>
 *   <li>{@code build_a2ui_client_event_prompt} and
 *       {@code is_a2ui_client_event} live in the unported
 *       {@code a2ui.runtime.prompt} submodule (Phase 4);
 *       {@code A2uiSupport.buildA2uiClientEventPrompt} returns
 *       a placeholder; {@code isA2uiClientEvent} returns
 *       {@code false} until the runtime lands.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class A2uiSupport {

    private A2uiSupport() {
    }

    // ── Re-exports ──

    public static String A2UI_ACTIVE_PROTOCOL_VERSION =
            A2uiProtocolSpec.ACTIVE_PROTOCOL_VERSION;
    public static String A2UI_CLIENT_EVENT_TYPE =
            A2uiProtocolSpec.CLIENT_EVENT_TYPE;
    public static String A2UI_OPEN_TAG = A2uiParser.A2UI_OPEN_TAG;
    public static String A2UI_CLOSE_TAG = A2uiParser.A2UI_CLOSE_TAG;

    public static A2uiProtocolSpec getProtocolSpec() {
        return A2uiProtocolSpec.getProtocolSpec();
    }

    public static A2uiProtocolSpec getProtocolSpec(String version) {
        return A2uiProtocolSpec.getProtocolSpec(version);
    }

    public static String buildA2uiPromptSection() {
        return A2uiProtocolSpec.buildA2uiPromptSection();
    }

    public static String buildA2uiPromptSection(
            String language, boolean includeBrowserWorkflows) {
        return A2uiProtocolSpec.buildA2uiPromptSection(language, includeBrowserWorkflows);
    }

    public static String formatA2uiForTextChannel(String content) {
        return A2uiProtocolSpec.formatA2uiForTextChannel(content);
    }

    public static String formatA2uiForTextChannel(String content, String version) {
        return A2uiProtocolSpec.formatA2uiForTextChannel(content, version);
    }

    public static String formatContentForChannel(String content, String channelId) {
        return A2uiProtocolSpec.formatContentForChannel(content, channelId);
    }

    public static String buildA2uiAutonomyInstruction(String language) {
        return A2uiPromptInstructions.buildA2uiAutonomyInstruction(language);
    }

    public static String buildA2uiBrowserWorkflowInstruction() {
        return A2uiPromptInstructions.buildA2uiBrowserWorkflowInstruction();
    }

    public static String buildA2uiGenerationDisabledInstruction(String language) {
        return A2uiPromptInstructions.buildA2uiGenerationDisabledInstruction(language);
    }

    public static A2uiStreamGuard A2UIStreamGuard() {
        return new A2uiStreamGuard();
    }

    // ── Stubs for unported runtime.prompt ──

    /**
     * Whether the given request is an A2UI client event.
     * Stub: returns {@code false} until {@code a2ui.runtime.prompt}
     * is ported (Phase 4).
     */
    public static boolean isA2uiClientEvent(Object value) {
        return value instanceof java.util.Map<?, ?> m
                && A2uiProtocolSpec.CLIENT_EVENT_TYPE.equals(String.valueOf(m.get("type")));
    }

    /**
     * Build the A2UI client-event model prompt.
     * Stub: returns a placeholder until {@code a2ui.runtime.prompt}
     * is ported (Phase 4).
     */
    public static String buildA2uiClientEventPrompt(
            java.util.Map<String, Object> content, String channel, String language) {
        return "A2UI client-event prompt 待 a2ui.runtime.prompt 接入 (channel=" + channel
                + ", language=" + language + ")";
    }

    // ── Re-export from a2ui.runtime.response_finalization ──

    /**
     * Validate and repair a complete assistant response when A2UI
     * is enabled. Re-export of
     * {@link A2uiResponseFinalization#finalizeA2uiAssistantContent}.
     */
    public static CompletableFuture<String> finalizeA2uiAssistantContent(
            String content,
            Object userQuery,
            String requestId,
            A2uiRuntimeFinalizer.RepairCall repairCall,
            boolean a2uiEnabled) {
        return A2uiResponseFinalization.finalizeA2uiAssistantContent(
                content, userQuery, requestId, repairCall, a2uiEnabled, null);
    }

    /**
     * Validate and repair a complete assistant response, with an
     * optional no-A2UI retry callback. Re-export of
     * {@link A2uiResponseFinalization#finalizeA2uiAssistantContent}.
     */
    public static CompletableFuture<String> finalizeA2uiAssistantContent(
            String content,
            Object userQuery,
            String requestId,
            A2uiRuntimeFinalizer.RepairCall repairCall,
            boolean a2uiEnabled,
            A2uiResponseFinalization.RetryWithoutA2UICall retryWithoutA2uiCall) {
        return A2uiResponseFinalization.finalizeA2uiAssistantContent(
                content, userQuery, requestId, repairCall, a2uiEnabled, retryWithoutA2uiCall);
    }
}
