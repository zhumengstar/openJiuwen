/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.interrupt;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns agent-core's matched-rule strings into something a client can render.
 *
 * <p>The engine reports what it matched as one packed string, e.g.
 * {@code tiered_policy:rules:rules[kill_ask]} or {@code file_guard:prefix:/etc/shadow}. That shape
 * is an engine-internal diagnostic: a client that wants to say "this command matched a restricted
 * command rule" would have to parse it, and every client would parse it differently. The projection
 * does it once, here, and keeps the original string alongside so nothing is lost.</p>
 *
 * @since 0.1.2
 */
final class MatchedRuleProjection {
    /** Rule the configuration author wrote under {@code rules}. */
    static final String COMMAND_RULE = "command_rule";

    /** Safety rule agent-core ships with. */
    static final String BUILTIN = "builtin";

    /** Decision taken from the tool's own entry, not from a rule about this call. */
    static final String TOOL = "tool";

    /** Decision taken from the configured default. */
    static final String DEFAULT = "default";

    /** Decision taken from agent-core's conservative shell analysis. */
    static final String SHELL_ANALYSIS = "shell_analysis";

    /** Anything else the engine may report; the raw string carries the detail. */
    static final String OTHER = "other";

    /** Identifiers the engine packs as {@code <group>[<id>]}, joined with {@code +}. */
    private static final Pattern BRACKETED_ID = Pattern.compile("\\[([^\\]]+)\\]");

    private MatchedRuleProjection() {
    }

    /**
     * Projects the rule hits.
     *
     * @param rawRules matched-rule strings, file-guard hits excluded
     * @return one entry per identifier, each with its source and the string it came from
     */
    static List<Map<String, Object>> rules(List<String> rawRules) {
        List<Map<String, Object>> projected = new ArrayList<>(rawRules.size());
        for (String raw : rawRules) {
            String source = sourceOf(raw);
            List<String> ids = identifiersOf(raw, source);
            for (String id : ids) {
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("id", id);
                entry.put("source", source);
                entry.put("raw", raw);
                projected.add(entry);
            }
        }
        return projected;
    }

    /**
     * Projects the file-guard hits.
     *
     * @param rawHits file-guard strings as the engine reported them
     * @return one entry per hit, with the guarded path and how it matched
     */
    static List<Map<String, Object>> fileGuardHits(List<String> rawHits) {
        List<Map<String, Object>> projected = new ArrayList<>(rawHits.size());
        for (String raw : rawHits) {
            // file_guard:prefix:<path> | file_guard:glob | file_guard:defaults
            String[] parts = raw.split(":", 3);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("path", parts.length > 2 ? parts[2] : "");
            entry.put("match", parts.length > 1 ? parts[1] : "");
            entry.put("raw", raw);
            projected.add(entry);
        }
        return projected;
    }

    private static String sourceOf(String raw) {
        if (raw.startsWith("tools.") || raw.startsWith("tiered_policy:tools.")) {
            return TOOL;
        }
        if (raw.startsWith("tiered_policy:defaults") || raw.startsWith("tiered_policy:fallback")) {
            return DEFAULT;
        }
        if (raw.startsWith("tiered_policy:builtin")) {
            return BUILTIN;
        }
        if (raw.startsWith("tiered_policy:rules")) {
            return COMMAND_RULE;
        }
        if (raw.startsWith("tiered_policy:shell_ast") || raw.startsWith("tiered_policy:shell_subcommands")) {
            return SHELL_ANALYSIS;
        }
        return OTHER;
    }

    private static List<String> identifiersOf(String raw, String source) {
        List<String> ids = new ArrayList<>();
        Matcher matcher = BRACKETED_ID.matcher(raw);
        while (matcher.find()) {
            ids.add(matcher.group(1));
        }
        if (!ids.isEmpty()) {
            return ids;
        }
        if (TOOL.equals(source)) {
            // tools.<name> and tools.<name>.* both identify the tool itself
            String name = raw.substring(raw.indexOf("tools.") + "tools.".length());
            ids.add(name.endsWith(".*") ? name.substring(0, name.length() - 2) : name);
            return ids;
        }
        // No identifier of its own: the entry still tells the client where the decision came from,
        // and the raw string carries whatever detail the engine added.
        ids.add("");
        return ids;
    }
}
