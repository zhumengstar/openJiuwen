/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025-2026. All rights reserved.
 */

package com.openjiuwen.swarm.common;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Hooks configuration model — defines the schema and matching logic for the
 * {@code hooks} section of {@code config.yaml}.
 *
 * <p>Mirrors {@code jiuwenswarm/common/hooks_config.py}.
 */
public final class HooksConfig {

    private static final Logger log = LoggerFactory.getLogger(HooksConfig.class);

    // ────────────────────────── Enumerations ──────────────────────────

    public enum HookType {
        COMMAND("command"),
        PROMPT("prompt");

        private final String wire;

        HookType(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    /**
     * The 17 events supported by the underlying capability.
     */
    public enum HookEvent {
        PRE_TOOL_USE("PreToolUse"),
        POST_TOOL_USE("PostToolUse"),
        POST_TOOL_USE_FAILURE("PostToolUseFailure"),
        STOP("Stop"),
        USER_PROMPT_SUBMIT("UserPromptSubmit"),
        SESSION_START("SessionStart"),
        SESSION_END("SessionEnd"),
        NOTIFICATION("Notification"),
        PERMISSION_REQUEST("PermissionRequest"),
        PERMISSION_DENIED("PermissionDenied"),
        SUBAGENT_START("SubagentStart"),
        SUBAGENT_STOP("SubagentStop"),
        CONFIG_CHANGE("ConfigChange"),
        INSTRUCTIONS_LOADED("InstructionsLoaded"),
        SETUP("Setup"),
        BEFORE_MODEL_CALL("BeforeModelCall"),
        AFTER_MODEL_CALL("AfterModelCall");

        private final String wire;

        HookEvent(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        public static HookEvent fromWire(String wire) {
            for (HookEvent e : values()) {
                if (e.wire.equals(wire)) {
                    return e;
                }
            }
            return null;
        }
    }

    // Events that execute at the AgentServer Rail layer (tool/agent lifecycle)
    private static final Set<HookEvent> AGENT_RAIL_EVENTS = EnumSet.of(
            HookEvent.PRE_TOOL_USE,
            HookEvent.POST_TOOL_USE,
            HookEvent.POST_TOOL_USE_FAILURE,
            HookEvent.STOP,
            HookEvent.PERMISSION_REQUEST,
            HookEvent.PERMISSION_DENIED,
            HookEvent.SUBAGENT_START,
            HookEvent.SUBAGENT_STOP,
            HookEvent.BEFORE_MODEL_CALL,
            HookEvent.AFTER_MODEL_CALL
    );

    // Events that execute at the Gateway layer (session/user interaction)
    private static final Set<HookEvent> GATEWAY_EVENTS = EnumSet.of(
            HookEvent.USER_PROMPT_SUBMIT,
            HookEvent.SESSION_START,
            HookEvent.SESSION_END,
            HookEvent.NOTIFICATION,
            HookEvent.CONFIG_CHANGE,
            HookEvent.INSTRUCTIONS_LOADED,
            HookEvent.SETUP
    );

    public static boolean isRailEvent(HookEvent event) {
        return AGENT_RAIL_EVENTS.contains(event);
    }

    public static boolean isGatewayEvent(HookEvent event) {
        return GATEWAY_EVENTS.contains(event);
    }

    // ────────────────────────── Hook configs ──────────────────────────

    /**
     * Configuration for a command-type hook.
     */
    public static final class CommandHookConfig {
        public String type = "command";
        public String command = "";
        public int timeout = 30;
        public String shell = "bash";
        public String statusMessage = "";
    }

    /**
     * Configuration for a prompt-type hook.
     */
    public static final class PromptHookConfig {
        public String type = "prompt";
        public String prompt = "";
        public int timeout = 15;
        public String model = "";
        public String statusMessage = "";
    }

    // ────────────────────────── HookMatcher ──────────────────────────

    /**
     * A matcher expression and its associated hooks.
     */
    public static final class HookMatcher {
        private final String matcher;
        private final List<Map<String, Object>> hooks;

        public HookMatcher(String matcher, List<Map<String, Object>> hooks) {
            this.matcher = matcher;
            this.hooks = hooks;
        }

        public String matcher() {
            return matcher;
        }

        public List<Map<String, Object>> hooks() {
            return hooks;
        }

        /**
         * Check whether {@code query} matches this matcher.
         *
         * @param query the primary matching field (tool_name for PreToolUse, source for SessionStart)
         * @return {@code true} when the query matches
         */
        public boolean matches(String query) {
            String pattern = matcher.strip();
            if (pattern.equals("*") || pattern.isEmpty()) {
                return true;
            }
            // "|" separated OR matching (but not when pattern starts with "^")
            if (pattern.contains("|") && !pattern.startsWith("^")) {
                String[] parts = pattern.split("\\|");
                for (String p : parts) {
                    if (matchSingle(p.strip(), query)) {
                        return true;
                    }
                }
                return false;
            }
            return matchSingle(pattern, query);
        }

        private static boolean matchSingle(String pattern, String query) {
            String safeQuery = query == null ? "" : query;
            if (pattern.equals(safeQuery)) {
                return true;
            }
            if (pattern.startsWith("^") || pattern.endsWith("$") || pattern.contains(".*")) {
                try {
                    Matcher matcher = Pattern.compile(pattern).matcher(safeQuery);
                    return matcher.find() && matcher.start() == 0;
                } catch (java.util.regex.PatternSyntaxException e) {
                    return false;
                }
            }
            return false;
        }
    }

    // ────────────────────────── HooksConfig ──────────────────────────

    /**
     * Top-level hooks configuration.
     */
    public static final class Config {
        private final Map<String, List<HookMatcher>> events;
        private final boolean disableAllHooks;

        public Config(Map<String, List<HookMatcher>> events, boolean disableAllHooks) {
            this.events = events;
            this.disableAllHooks = disableAllHooks;
        }

        public Config() {
            this.events = Map.of();
            this.disableAllHooks = false;
        }

        public boolean disableAllHooks() {
            return disableAllHooks;
        }

        public Map<String, List<HookMatcher>> events() {
            return events;
        }

        /**
         * Get all hook configurations matching the given event and query.
         *
         * @param event the event name (e.g. "PreToolUse")
         * @param query the primary matching field
         * @return a list of matching hook config maps
         */
        public List<Map<String, Object>> match(String event, String query) {
            if (disableAllHooks) {
                return List.of();
            }
            List<HookMatcher> matchers = events.get(event);
            if (matchers == null) {
                return List.of();
            }
            List<Map<String, Object>> result = new ArrayList<>();
            for (HookMatcher m : matchers) {
                if (m.matches(query)) {
                    for (Map<String, Object> hook : m.hooks()) {
                        result.add(new HashMap<>(hook));
                    }
                }
            }
            return result;
        }

        /**
         * Return a summary of each event's hook counts (for the /hooks command UI).
         */
        public List<Map<String, Object>> getEventSummary() {
            List<Map<String, Object>> summaries = new ArrayList<>();
            for (HookEvent event : HookEvent.values()) {
                List<HookMatcher> matchers = events.get(event.wire());
                if (matchers == null) {
                    matchers = List.of();
                }
                int totalHooks = 0;
                List<Map<String, Object>> matcherDetails = new ArrayList<>();
                for (HookMatcher m : matchers) {
                    totalHooks += m.hooks().size();
                    matcherDetails.add(Map.of(
                            "matcher", m.matcher(),
                            "hook_count", m.hooks().size(),
                            "hooks", m.hooks()
                    ));
                }
                summaries.add(Map.of(
                        "name", event.wire(),
                        "total_hooks", totalHooks,
                        "matchers", matcherDetails
                ));
            }
            return summaries;
        }
    }

    // ────────────────────────── Loader ──────────────────────────

    /**
     * Load hooks configuration from the {@code hooks} section of {@code config.yaml}.
     *
     * @param configBase the full config map, or {@code null} to auto-read from {@link Config#getConfig()}
     * @return the parsed hooks configuration
     */
    @SuppressWarnings("unchecked")
    public static Config loadHooksConfig(Map<String, Object> configBase) {
        Map<String, Object> base = configBase;
        if (base == null) {
            base = com.openjiuwen.swarm.common.Config.getConfig();
        }
        Object hooksSectionObj = base == null ? null : base.get("hooks");
        if (!(hooksSectionObj instanceof Map<?, ?> hooksSection)) {
            return new Config();
        }
        boolean disableAll = false;
        Object disableVal = hooksSection.get("disable_all_hooks");
        if (disableVal instanceof Boolean b) {
            disableAll = b;
        }
        Map<String, List<HookMatcher>> events = new HashMap<>();
        for (HookEvent event : HookEvent.values()) {
            Object eventConfigsObj = hooksSection.get(event.wire());
            if (!(eventConfigsObj instanceof List<?> eventConfigs)) {
                if (eventConfigsObj != null) {
                    log.warn("hooks config: event {} expects a list, got {}",
                            event.wire(), eventConfigsObj.getClass().getSimpleName());
                }
                continue;
            }
            List<HookMatcher> matchers = new ArrayList<>();
            for (Object entry : eventConfigs) {
                if (!(entry instanceof Map<?, ?> entryMap)) {
                    log.warn("hooks config: entry in event {} expects a dict, got {}",
                            event.wire(), entry == null ? "null" : entry.getClass().getSimpleName());
                    continue;
                }
                Object matcherVal = entryMap.get("matcher");
                String matcher = matcherVal == null ? "*" : String.valueOf(matcherVal);
                Object hooksVal = entryMap.get("hooks");
                List<Map<String, Object>> hooksList = new ArrayList<>();
                if (hooksVal instanceof List<?> hl) {
                    for (Object h : hl) {
                        if (h instanceof Map<?, ?> hm) {
                            hooksList.add((Map<String, Object>) hm);
                        }
                    }
                }
                matchers.add(new HookMatcher(matcher, hooksList));
            }
            if (!matchers.isEmpty()) {
                events.put(event.wire(), matchers);
            }
        }
        return new Config(events, disableAll);
    }

    /**
     * Load hooks configuration from the default config source.
     *
     * @return the parsed hooks configuration
     */
    public static Config loadHooksConfig() {
        return loadHooksConfig(null);
    }
}
