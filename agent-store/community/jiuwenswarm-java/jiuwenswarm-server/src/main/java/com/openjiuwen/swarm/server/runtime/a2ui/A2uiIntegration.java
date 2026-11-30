/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.a2ui;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Integration helpers for wiring A2UI into jiuwenswarm host modules.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/a2ui/integration.py}. The Java
 * port keeps the host branching small and delegates protocol work to the
 * versioned Java A2UI implementation.</p>
 *
 * @since 0.2.5
 */
public class A2uiIntegration {

    /** Default A2UI config payload used as a fallback. */
    public static final Map<String, String> DEFAULT_CONFIG_PAYLOAD;
    static {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("a2ui_enabled", "false");
        m.put("a2ui_generation_enabled", "false");
        m.put("a2ui_rendering_enabled", "false");
        DEFAULT_CONFIG_PAYLOAD = Map.copyOf(m);
    }

    /** Map of Web config keys to A2UI config.yaml keys. */
    private static final Map<String, String> WEB_CONFIG_KEY_MAP = Map.of(
            "a2ui_generation_enabled", "generation_enabled",
            "a2ui_rendering_enabled", "rendering_enabled");

    /** A2UI's native channel id. */
    public static final String A2UI_CHANNEL_ID = "web";

    private A2uiIntegration() {
    }

    // ── Channel / bool helpers ──

    /** Whether the channel can natively run A2UI. Mirrors Python's
     * {@code is_a2ui_channel}. */
    public static boolean isA2uiChannel(String channel) {
        return A2UI_CHANNEL_ID.equalsIgnoreCase(
                String.valueOf(channel == null ? "" : channel).strip());
    }

    /** Normalize a config boolean value (string or bool) to a bool. */
    public static boolean toBool(Object value) {
        if (value instanceof Boolean b) {
            return b;
        }
        String s = value == null ? "" : String.valueOf(value).strip().toLowerCase();
        return "true".equals(s) || "1".equals(s) || "yes".equals(s) || "on".equals(s);
    }

    /** Render a bool as the Web config string format. */
    public static String boolText(boolean value) {
        return value ? "true" : "false";
    }

    // ── Prompt + finalize integration ──

    /**
     * Build a model prompt for an A2UI client event when the
     * feature is enabled. Mirrors Python's
     * {@code build_user_prompt_if_a2ui_event}.
     *
     * <p>Returns {@code null} when the payload is not an A2UI client event, the
     * channel cannot run A2UI, or generation is disabled.</p>
     */
    public static String buildUserPromptIfA2uiEvent(
            Object content, String channel, String language) {
        if (!isA2uiChannel(channel)) {
            return null;
        }
        if (!(content instanceof Map<?, ?> m)
                || !"a2ui.client_event".equals(m.get("type"))) {
            return null;
        }
        if (!A2uiConfig.getCurrentA2uiConfig().generationEnabled()) {
            return null;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("source", channel);
        payload.put("preferred_response_language", language);
        payload.put("type", A2uiProtocolSpec.CLIENT_EVENT_TYPE);
        payload.put("protocolVersion", m.containsKey("protocolVersion")
                ? m.get("protocolVersion") : A2uiProtocolSpec.ACTIVE_PROTOCOL_VERSION);
        payload.put("event", m.containsKey("event") ? m.get("event") : Map.of());
        String prefix = isChinese(language)
                ? "你收到了一次 A2UI 组件交互。请把 event.userAction.context 视为用户提交的值。"
                        + "对于普通表单或按钮提交，请直接、简洁地使用首选回复语言回答。"
                        + "不要调用工具、读写记忆或创建文件，除非该 action 明确要求外部工作。\n"
                : "You receive an A2UI component interaction. Treat event.userAction.context as values "
                        + "submitted by the user. For normal form/button submissions, answer directly and "
                        + "concisely in the preferred response language. Do not call tools, read/write memory, "
                        + "or create files unless the action explicitly requests external work.\n";
        return prefix + com.openjiuwen.swarm.server.runtime.skill.skilldev.JsonWriter.toJson(payload);
    }

    /**
     * Validate / repair an A2UI assistant response. Mirrors Python's
     * {@code finalize_assistant_response_if_a2ui}. Returns the
     * content unchanged for now; the real repair loop is in
     * {@code a2ui.runtime.response_finalization}.
     */
    public static CompletionStage<String> finalizeAssistantResponseIfA2ui(
            String content, String channel, Object userQuery, String requestId) {
        if (!isA2uiChannel(channel)) {
            return CompletableFuture.completedFuture(content);
        }
        return CompletableFuture.completedFuture(content);
    }

    /**
     * Retain the legacy gateway hook. Web payloads keep raw A2UI
     * blocks for the frontend renderer; non-Web channels bypass
     * A2UI entirely (the v0.8 text fallback path is removed).
     * Mirrors Python's
     * {@code apply_non_web_text_fallback_to_payload}.
     */
    public static Map<String, Object> applyNonWebTextFallbackToPayload(
            Map<String, Object> payload, String channelId) {
        return payload;
    }

    // ── Web config payload ──

    /**
     * Return the user-facing Web config payload fields for the A2UI
     * section. Mirrors Python's
     * {@code get_a2ui_config_payload}.
     */
    public static Map<String, String> getA2uiConfigPayload(
            Map<String, Object> rawConfig) {
        Map<String, String> out = new LinkedHashMap<>();
        Object generation = rawConfig == null ? null : rawConfig.get("generation_enabled");
        Object rendering = rawConfig == null ? null : rawConfig.get("rendering_enabled");
        boolean gen = toBool(generation);
        boolean ren = toBool(rendering);
        out.put("a2ui_enabled", boolText(gen || ren));
        out.put("a2ui_generation_enabled", boolText(gen));
        out.put("a2ui_rendering_enabled", boolText(ren));
        return out;
    }

    /**
     * Return the fallback Web config payload. Mirrors Python's
     * {@code get_default_a2ui_config_payload}.
     */
    public static Map<String, String> getDefaultA2uiConfigPayload() {
        return new LinkedHashMap<>(DEFAULT_CONFIG_PAYLOAD);
    }

    /**
     * Validate and map one Web A2UI config update to config.yaml
     * keys. Returns (ok, mappedUpdate, errorMessage). Mirrors
     * Python's {@code validate_a2ui_config_update}.
     */
    public static A2uiConfigUpdateResult validateA2uiConfigUpdate(
            String paramKey, Object value) {
        boolean normalized = toBool(value);
        if ("a2ui_enabled".equals(paramKey)) {
            Map<String, Object> update = new LinkedHashMap<>();
            update.put("generation_enabled", normalized);
            update.put("rendering_enabled", normalized);
            return new A2uiConfigUpdateResult(true, update, "");
        }
        String configKey = WEB_CONFIG_KEY_MAP.get(paramKey);
        if (configKey == null) {
            return new A2uiConfigUpdateResult(false, Map.of(),
                    "Unknown A2UI config key: " + paramKey);
        }
        Map<String, Object> update = new LinkedHashMap<>();
        update.put(configKey, normalized);
        return new A2uiConfigUpdateResult(true, update, "");
    }

    /** Three-tuple result for {@link #validateA2uiConfigUpdate}. */
    public record A2uiConfigUpdateResult(
            boolean ok, Map<String, Object> mappedUpdate, String errorMessage) {
    }

    /** Marker interface for the runtime config (deferred). */
    public interface A2uiRuntimeConfig {
        boolean isGenerationEnabled();
        boolean isRenderingEnabled();

        static A2uiRuntimeConfig disabled() {
            return new A2uiRuntimeConfig() {
                @Override
                public boolean isGenerationEnabled() {
                    return false;
                }

                @Override
                public boolean isRenderingEnabled() {
                    return false;
                }
            };
        }
    }

    private static boolean isChinese(String language) {
        return "zh".equalsIgnoreCase(language) || "cn".equalsIgnoreCase(language);
    }
}
