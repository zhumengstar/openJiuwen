/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.util.Map;
import java.util.Set;

/**
 * Unified run-mode resolution (Web composable mode + legacy full modes),
 * mirroring {@code jiuwenswarm/common/mode_matrix.py}.
 *
 * <p>Background: the repository has long had two orthogonal concepts.
 *
 * <ul>
 *   <li>{@code work_mode}: {@code work} / {@code code}, indicating the work
 *       environment (project ownership, Git context).</li>
 *   <li>{@code mode}: determines the adapter (Deep / Code), single agent vs.
 *       cluster, and whether plan mode is active.</li>
 * </ul>
 *
 * <p>The web frontend expresses only three values: {@code agent} /
 * {@code agent.plan} / {@code team}. Of those, {@code work_mode} determines
 * whether to use the work profile or code profile. This module combines those
 * two fields into the backend's existing {@code manager_mode} /
 * {@code sub_mode} / {@code canonical_mode} triple. The web's
 * {@code team + code} combination normalizes to {@code code.team} (TUI
 * displays it as {@code team.code}).
 *
 * <p>TUI, CLI, IM, cron and other clients can send the full mode string
 * directly. This module also normalizes the formal alias {@code team.plan} to
 * {@code team.plan.normal}, and routes the two Team Plan profiles to
 * DeepAdapter (normal) and CodeAdapter (code) respectively.
 *
 * @since 0.3.0
 */
public final class ModeMatrix {
    private ModeMatrix() {
    }

    // Web composable modes
    public static final String WEB_BASE_AGENT = "agent";
    public static final String WEB_PLAN_AGENT = "agent.plan";
    public static final Set<String> WEB_COMPOSABLE_MODES = Set.of(
            WEB_BASE_AGENT, WEB_PLAN_AGENT, "team");

    // Team plan canonical modes and aliases
    public static final String TEAM_PLAN_NORMAL_MODE = "team.plan.normal";
    public static final String TEAM_PLAN_CODE_MODE = "team.plan.code";

    /** Mode aliases — normalized to canonical IDs. */
    public static final Map<String, String> MODE_ALIASES = Map.of(
            "team.plan", TEAM_PLAN_NORMAL_MODE,
            "team.code", "code.team"
    );

    /** All canonical modes that represent a cluster. */
    public static final Set<String> TEAM_CANONICAL_MODES = Set.of(
            "team", TEAM_PLAN_NORMAL_MODE, "code.team", TEAM_PLAN_CODE_MODE);

    /** All canonical modes that are "in plan". */
    public static final Set<String> PLAN_CANONICAL_MODES = Set.of(
            "agent.plan", "code.plan", TEAM_PLAN_NORMAL_MODE, TEAM_PLAN_CODE_MODE);

    /** Plan → normal exit mode. */
    private static final Map<String, String> PLAN_EXIT_MODES = Map.of(
            "agent.plan", "agent",
            "code.plan", "code.normal",
            TEAM_PLAN_NORMAL_MODE, "team",
            TEAM_PLAN_CODE_MODE, "code.team"
    );

    /** (mode, work_mode) → (manager_mode, sub_mode, canonical_mode). */
    private static final Map<String, Triple> WEB_MODE_TABLE = Map.of(
            WEB_BASE_AGENT + "|work", new Triple("agent", null, "agent"),
            WEB_PLAN_AGENT + "|work", new Triple("agent", "plan", "agent.plan"),
            WEB_BASE_AGENT + "|code", new Triple("code", "normal", "code.normal"),
            WEB_PLAN_AGENT + "|code", new Triple("code", "plan", "code.plan"),
            "team|work", new Triple("team", null, "team"),
            "team|code", new Triple("code", "team", "code.team")
    );

    /** One resolved mode triple. */
    private record Triple(String managerMode, String subMode, String canonicalMode) {
    }

    /**
     * Resolved mode view for a single request.
     *
     * @param managerMode        AgentManager / adapter selection mode.
     * @param subMode           sub-mode ({@code normal}/{@code plan}/{@code team}/{@code null}).
     * @param canonicalMode     canonical mode written back to {@code params["mode"]}.
     * @param workMode          normalized {@code work}/{@code code}; {@code null} for legacy.
     * @param plan             whether this request is in plan mode.
     * @param team             whether this request is a cluster mode.
     * @param codeProfile       whether this request uses CodeAdapter / code team profile.
     * @param profile          the profile ({@code normal} / {@code code}).
     * @param normalMode       the canonical mode to exit plan back to.
     * @param fromWebComposition whether this came from Web's mode + work_mode.
     */
    public record ResolvedMode(
            String managerMode,
            String subMode,
            String canonicalMode,
            String workMode,
            boolean plan,
            boolean team,
            boolean codeProfile,
            String profile,
            String normalMode,
            boolean fromWebComposition) {
    }

    /**
     * Normalize the mode in a request to a lowercase string, falling back to
     * {@code agent} when empty.
     */
    public static String normalizeModeText(Object rawMode) {
        Object rawValue = rawMode;
        if (rawMode instanceof Enum<?> e) {
            rawValue = e.name();
        }
        String text = (rawValue instanceof String s) ? s.strip().toLowerCase() : "";
        return text.isEmpty() ? "agent" : text;
    }

    /** Normalize mode text and resolve formal aliases. */
    public static String canonicalizeModeText(Object rawMode) {
        String text = normalizeModeText(rawMode);
        return MODE_ALIASES.getOrDefault(text, text);
    }

    /**
     * Normalize a {@code work_mode} to {@code work}/{@code code}; return
     * {@code null} when invalid.
     */
    public static String normalizeWorkMode(Object raw) {
        if (!(raw instanceof String s)) {
            return null;
        }
        String value = s.strip().toLowerCase();
        return WorkMode.SUPPORTED_WORK_MODES.contains(value) ? value : null;
    }

    /**
     * Read the explicit {@code work_mode} from request params; {@code null}
     * when missing or invalid.
     */
    public static String readRequestWorkMode(Map<String, Object> params) {
        if (params == null) {
            return null;
        }
        return normalizeWorkMode(params.get("work_mode"));
    }

    /** Whether the given mode participates in Web's mode + work_mode composition. */
    public static boolean isWebComposableMode(String modeText) {
        return WEB_COMPOSABLE_MODES.contains(modeText);
    }

    /** Whether the canonical mode is in plan. */
    public static boolean isPlanMode(Object canonicalMode) {
        return PLAN_CANONICAL_MODES.contains(canonicalizeModeText(canonicalMode));
    }

    /** Whether the canonical mode is a cluster. */
    public static boolean isTeamMode(Object canonicalMode) {
        return TEAM_CANONICAL_MODES.contains(canonicalizeModeText(canonicalMode));
    }

    /** Whether the mode is either normal or code Team Plan. */
    public static boolean isTeamPlanMode(Object mode) {
        String text = canonicalizeModeText(mode);
        return text.equals(TEAM_PLAN_NORMAL_MODE) || text.equals(TEAM_PLAN_CODE_MODE);
    }

    /** Whether the mode selects the code profile. */
    public static boolean isCodeProfileMode(Object mode) {
        String text = canonicalizeModeText(mode);
        return Set.of("code.normal", "code.plan", "code.team", TEAM_PLAN_CODE_MODE).contains(text);
    }

    /** The normal mode to exit plan back to. Non-plan modes returned as-is. */
    public static String baseModeWithoutPlan(Object canonicalMode) {
        String text = canonicalizeModeText(canonicalMode);
        return PLAN_EXIT_MODES.getOrDefault(text, text);
    }

    /**
     * Compose the Web {@code mode} + {@code work_mode} into a backend triple.
     *
     * @return a 3-element array {@code [managerMode, subMode, canonicalMode]},
     *         or {@code null} when not a Web composition
     */
    public static String[] composeWebMode(String modeText, String workMode) {
        Triple t = WEB_MODE_TABLE.get(modeText + "|" + workMode);
        if (t == null) {
            return null;
        }
        return new String[]{t.managerMode(), t.subMode(), t.canonicalMode()};
    }

    /**
     * Functional interface for the legacy mode resolver.
     */
    @FunctionalInterface
    public interface LegacyResolver {
        String[] resolve(String modeText, String workMode);
    }

    /**
     * Resolve a request's run mode.
     *
     * <p>Priority: the Web composition branch, which fires when the request
     * simultaneously has a valid {@code work_mode} and a Web-base mode. All
     * other values ({@code code.plan} / {@code code.team} / {@code team.plan.*}
     * / {@code agent.fast} etc.) go to the {@code legacyResolver}.
     *
     * @param params         request params
     * @param legacyResolver the legacy resolver function
     * @param workMode       caller-resolved work_mode (e.g. from session metadata),
     *                       takes priority over {@code params["work_mode"]}
     * @return the resolved mode
     */
    public static ResolvedMode resolveRequestMode(
            Map<String, Object> params, LegacyResolver legacyResolver, Object workMode) {
        Object rawMode = (params != null) ? params.get("mode") : null;
        String modeText = canonicalizeModeText(rawMode);
        String wm = normalizeWorkMode(workMode);
        if (wm == null) {
            wm = readRequestWorkMode(params);
        }

        if (wm != null && isWebComposableMode(modeText)) {
            String[] composed = composeWebMode(modeText, wm);
            if (composed != null) {
                String managerMode = composed[0];
                String subMode = composed[1];
                String canonicalMode = composed[2];
                return new ResolvedMode(
                        managerMode, subMode, canonicalMode, wm,
                        PLAN_CANONICAL_MODES.contains(canonicalMode),
                        TEAM_CANONICAL_MODES.contains(canonicalMode),
                        "code".equals(wm),
                        "code".equals(wm) ? "code" : "normal",
                        baseModeWithoutPlan(canonicalMode),
                        true
                );
            }
        }

        String[] legacy = legacyResolver.resolve(modeText, wm);
        String managerMode = legacy[0];
        String subMode = legacy.length > 1 ? legacy[1] : null;
        String canonicalMode = legacy.length > 2 ? legacy[2] : modeText;
        return new ResolvedMode(
                managerMode, subMode, canonicalMode, wm,
                PLAN_CANONICAL_MODES.contains(canonicalMode),
                TEAM_CANONICAL_MODES.contains(canonicalMode),
                "code".equals(managerMode),
                "code".equals(managerMode) ? "code" : "normal",
                baseModeWithoutPlan(canonicalMode),
                false
        );
    }

    /** Convenience overload with no pre-resolved work_mode. */
    public static ResolvedMode resolveRequestMode(
            Map<String, Object> params, LegacyResolver legacyResolver) {
        return resolveRequestMode(params, legacyResolver, null);
    }
}
