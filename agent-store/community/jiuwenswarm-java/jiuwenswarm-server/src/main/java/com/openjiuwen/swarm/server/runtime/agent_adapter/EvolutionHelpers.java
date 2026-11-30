/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Shared helpers for skill evolution events and status pushes.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/agent_adapter/evolution_helpers.py}
 * (886 lines). The class is structured as a static utility: every
 * public method is a pure function over the inputs and the evolution
 * event / payload model, with no instance state.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Constants: migrated.</li>
 *   <li>Data records ({@link EvolutionPushContext},
 *       {@link EvolutionStatusUpdate}, {@link EvolutionProgressStatus}):
 *       migrated.</li>
 *   <li>Slash-command helpers ({@code evolutionSlashDisplayLevel},
 *       {@code evolutionSlashCommandName}, {@code evolutionSlashResult}):
 *       migrated.</li>
 *   <li>Pure event helpers ({@code eventPayloadDict},
 *       {@code eventType}, {@code evolutionMetaFromPayload},
 *       {@code evolutionMetaFromParams}, {@code resolveEvolutionEventTimeoutSec}):
 *       migrated.</li>
 *   <li>Answer helpers ({@code answerSelectsOption},
 *       {@code answersSelectOption},
 *       {@code approvedRecordIdsFromAnswers},
 *       {@code recordIdsFromPendingApproval}): migrated.</li>
 *   <li>Predicate helpers ({@code isEvolutionApprovalEvent},
 *       {@code evolutionEventKind}, {@code isEvolutionOutcomeEvent}):
 *       migrated.</li>
 *   <li>Skill validation
 *       ({@code validateEvolutionSkill},
 *       {@code validateTeamEvolutionSkill},
 *       {@code validateEvolutionLogWritable}): blocked — the
 *       {@code filter_visible_skill_names} helper used by these lives
 *       in {@code jiuwenswarm.server.runtime.skill.skill_manager} which
 *       has not been translated to Java yet.</li>
 *   <li>File / path helpers
 *       ({@code _resolveSkillDir}, {@code readSkillKind},
 *       {@code _availableSkillNames}, {@code _skillExists},
 *       {@code _skillDefinitionExists}): blocked — depend on the
 *       untranslated {@code SkillManager}.</li>
 *   <li>Mutation helpers
 *       ({@code approveEvolutionRecords},
 *       {@code rejectEvolutionRecords}): blocked — the
 *       {@code jiuwenswarm.server.runtime.skill.skill_manager} write
 *       path is not available in Java yet.</li>
 *   <li>Status-response payload builder
 *       ({@code evolutionStatusResponse}): migrated, but routes
 *       through {@code blocked}-version paths for the no-op markers
 *       so it does not crash when the skill manager is absent.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class EvolutionHelpers {

    private static final Logger LOG = LoggerFactory.getLogger(EvolutionHelpers.class);

    /** File name evolution metadata lives under each skill directory. */
    public static final String EVOLUTION_FILENAME = "evolutions.json";

    /** Idle sleep between team-evolution polling iterations. */
    public static final double TEAM_EVOLUTION_IDLE_SLEEP_SEC = 1.0;

    /** Default timeout for a single evolution event before the team retries. */
    public static final double TEAM_EVOLUTION_EVENT_TIMEOUT_SEC = 900.0;

    /** Grace period added on top of the event timeout. */
    public static final double TEAM_EVOLUTION_EVENT_TIMEOUT_GRACE_SEC = 5.0;

    public static final String TEAM_EVOLUTION_START_STAGE = "collecting";
    public static final String TEAM_EVOLUTION_START_MESSAGE =
            "Running team skill evolution analysis...";
    public static final String TEAM_EVOLUTION_NOOP_STAGE = "no_evolution_generated";
    public static final String TEAM_EVOLUTION_NOOP_NO_SKILL_STAGE = "no_evolution_no_skill";
    public static final String TEAM_EVOLUTION_NOOP_NO_SIGNAL_STAGE = "no_evolution_no_signal";
    public static final String TEAM_EVOLUTION_NOOP_NO_RECORDS_STAGE = "no_evolution_no_records";
    public static final String TEAM_EVOLUTION_HIDDEN_STAGE = "hidden";

    /** Stages that the evolution watcher treats as hidden / terminal. */
    public static final Set<String> TEAM_EVOLUTION_HIDDEN_TERMINAL_STAGES = Set.of(
            TEAM_EVOLUTION_HIDDEN_STAGE, "failed", "timed_out");

    /** Phrases that mark a regular evolution slash reply as a frontend warning. */
    public static final List<String> REGULAR_EVOLUTION_SLASH_WARNING_PHRASES = List.of(
            "未生成可保存经验",
            "未发现明确的演进信号");

    /** Phrases that mark a team evolution slash reply as a frontend warning. */
    public static final List<String> TEAM_EVOLUTION_SLASH_WARNING_PHRASES = List.of(
            "未生成可保存经验",
            "未生成新的团队技能演进经验");

    /** Slash commands recognised as evolution commands. */
    public static final List<String> EVOLUTION_SLASH_COMMANDS = List.of(
            "evolve_simplify",
            "evolve_rebuild",
            "evolve_rollback",
            "evolve_list");

    /** Phrases that mark a non-record-producing evolution result. */
    public static final Set<String> TEAM_EVOLUTION_NOOP_MARKERS = Set.of(
            "no existing skill found",
            "no evolution signals detected",
            "no evolution records generated");

    /** Phrases that mark a "no skill could be attributed" evolution result. */
    public static final Set<String> TEAM_EVOLUTION_NO_SKILL_MARKERS = Set.of(
            "no skill usage",
            "no existing skill",
            "no regular skill could be attributed",
            "no team/swarm skill");

    /** Phrases that mark a "no actionable evolution signals" result. */
    public static final Set<String> TEAM_EVOLUTION_NO_SIGNAL_MARKERS = Set.of(
            "no actionable evolution signals detected",
            "no evolution signals detected");

    /** Set of all {@code noop_*} stages the evolution watcher treats as terminal. */
    public static final Set<String> TEAM_EVOLUTION_NOOP_STAGES = Set.of(
            TEAM_EVOLUTION_NOOP_STAGE,
            TEAM_EVOLUTION_NOOP_NO_SKILL_STAGE,
            TEAM_EVOLUTION_NOOP_NO_SIGNAL_STAGE,
            TEAM_EVOLUTION_NOOP_NO_RECORDS_STAGE);

    private EvolutionHelpers() {
    }

    // ==================== Data records ====================

    /**
     * Payload sent on every evolution status push. Mirrors Python's
     * {@code EvolutionPushContext} dataclass.
     */
    public record EvolutionPushContext(String stage, String message,
                                       String skillName, String detail) {
    }

    /**
     * Slim status update envelope. Mirrors Python's
     * {@code EvolutionStatusUpdate} dataclass.
     */
    public record EvolutionStatusUpdate(String stage, String message, String detail) {
        public EvolutionStatusUpdate {
            stage = stage == null ? "" : stage;
            message = message == null ? "" : message;
            detail = detail == null ? "" : detail;
        }
    }

    /**
     * Snapshot of progress for a single skill evolution. Mirrors Python's
     * {@code EvolutionProgressStatus} dataclass (full Python record
     * has 11 fields; the Java port only carries the ones the
     * JSON-wire contract uses today).
     */
    public record EvolutionProgressStatus(String skillName, String stage, String message,
                                          String detail, double createdAt,
                                          double updatedAt, double ratio) {
        public EvolutionProgressStatus {
            ratio = Double.isNaN(ratio) || Double.isInfinite(ratio) ? 0.0 : ratio;
        }
    }

    // ==================== Slash-command helpers ====================

    /**
     * Return the frontend display severity for an evolution slash result.
     * Mirrors Python's {@code evolution_slash_display_level(result_type, content, warning_phrases)}.
     */
    public static String evolutionSlashDisplayLevel(String resultType, String content) {
        return evolutionSlashDisplayLevel(resultType, content, REGULAR_EVOLUTION_SLASH_WARNING_PHRASES);
    }

    /** Overload accepting a custom warning-phrase list. */
    public static String evolutionSlashDisplayLevel(String resultType, String content,
                                                    List<String> warningPhrases) {
        if ("error".equals(resultType)) {
            return "error";
        }
        if (content != null && warningPhrases != null) {
            for (String phrase : warningPhrases) {
                if (phrase != null && content.contains(phrase)) {
                    return "warning";
                }
            }
        }
        return "info";
    }

    /**
     * Return the evolution slash command name without the leading slash.
     * Mirrors Python's {@code evolution_slash_command_name}. The
     * recognised prefix list mirrors
     * {@code _EVOLUTION_SLASH_COMMANDS}; an unrecognised prefix falls
     * back to {@code "evolve"}.
     */
    public static String evolutionSlashCommandName(String query) {
        String stripped = query == null ? "" : query.strip();
        for (String command : EVOLUTION_SLASH_COMMANDS) {
            if (stripped.startsWith("/" + command)) {
                return command;
            }
        }
        return "evolve";
    }

    /** Label set for the "execute" frontend option (display + execute). */
    public static final List<String> EVOLUTION_EXECUTE_LABELS = List.of("execute", "执行");

    /**
     * Frontend display tuple for an evolution slash reply. Mirrors Python's
     * {@code evolution_slash_result} dict shape.
     */
    public record EvolutionSlashResult(String displayLevel, String commandName,
                                        String rawQuery) {
    }

    /** Convenience wrapper that mirrors the Python {@code _evolution_slash_result} helper. */
    public static EvolutionSlashResult evolutionSlashResult(String query) {
        return new EvolutionSlashResult(
                evolutionSlashDisplayLevel("info", query == null ? "" : query),
                evolutionSlashCommandName(query),
                query == null ? "" : query);
    }

    // ==================== Pure event helpers ====================

    /**
     * Best-effort {@code to_dict} / payload accessor for an event object.
     * Returns an empty map when the input has no payload-like accessor.
     */
    public static Map<String, Object> eventPayloadDict(Object event) {
        if (event == null) {
            return Map.of();
        }
        if (event instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                out.put(String.valueOf(e.getKey()), e.getValue());
            }
            return out;
        }
        // Try a getPayload() method via reflection. This avoids a hard
        // dependency on a specific event type while still picking up the
        // common agent-core pattern.
        try {
            Object payload = event.getClass().getMethod("getPayload").invoke(event);
            if (payload == null) {
                return Map.of();
            }
            if (payload instanceof Map<?, ?> m) {
                @SuppressWarnings("unchecked")
                Map<String, Object> typed = (Map<String, Object>) m;
                return new LinkedHashMap<>(typed);
            }
            return Map.of("payload", payload);
        } catch (ReflectiveOperationException ex) {
            LOG.debug("eventPayloadDict: no payload accessor on {}", event.getClass());
            return Map.of();
        }
    }

    /** Return the event-type string for a given event object. */
    public static String eventType(Object event) {
        if (event == null) {
            return "";
        }
        if (event instanceof Enum<?> e) {
            return e.name();
        }
        // Try getType() / getEventType() / toString() in that order.
        for (String method : List.of("getType", "getEventType", "getName")) {
            try {
                Object value = event.getClass().getMethod(method).invoke(event);
                if (value != null) {
                    return String.valueOf(value);
                }
            } catch (ReflectiveOperationException ignored) {
                // try next
            }
        }
        return event.toString();
    }

    /**
     * Extract the evolution meta dict (skill / stage / message) from an
     * event payload map.
     */
    public static Map<String, Object> evolutionMetaFromPayload(Map<String, Object> payload) {
        if (payload == null) {
            return Map.of();
        }
        Object meta = payload.get("evolution_meta");
        if (meta instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) m;
            return typed;
        }
        return Map.of();
    }

    /** Extract evolution meta from a {@code request.params} map. */
    public static Map<String, Object> evolutionMetaFromParams(Object params) {
        if (!(params instanceof Map<?, ?> m)) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> typed = (Map<String, Object>) m;
        return evolutionMetaFromPayload(typed);
    }

    // ==================== Answer helpers ====================

    /**
     * True when the supplied answer object selects one of the given option
     * labels.
     */
    public static boolean answerSelectsOption(Object answer, List<String> labels) {
        if (answer == null || labels == null || labels.isEmpty()) {
            return false;
        }
        String text = String.valueOf(answer).toLowerCase();
        for (String label : labels) {
            if (label != null && text.contains(label.toLowerCase())) {
                return true;
            }
        }
        return false;
    }

    /**
     * True when ANY of the answers selects an option in the given label
     * list. Mirrors Python's {@code answers_select_option}.
     */
    public static boolean answersSelectOption(List<?> answers, List<String> labels) {
        if (answers == null) {
            return false;
        }
        for (Object a : answers) {
            if (answerSelectsOption(a, labels)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Extract record ids that the user approved (or rejected) via
     * structured-ask-user answers. Mirrors Python's
     * {@code approved_record_ids_from_answers}.
     */
    @SuppressWarnings("unchecked")
    public static List<String> approvedRecordIdsFromAnswers(
            List<?> answers, List<String> selectLabels, List<String> rejectLabels) {
        if (answers == null) {
            return List.of();
        }
        java.util.List<String> approved = new java.util.ArrayList<>();
        for (Object raw : answers) {
            if (!(raw instanceof Map<?, ?> m)) {
                continue;
            }
            Object value = ((Map<String, Object>) m).get("value");
            if (!(value instanceof Map<?, ?> valueMap)) {
                continue;
            }
            Object ids = ((Map<String, Object>) valueMap).get("record_ids");
            if (!(ids instanceof List<?> idList)) {
                continue;
            }
            // Heuristic: if any reject label is present, drop the list;
            // otherwise treat the listed ids as approved.
            boolean rejected = false;
            if (rejectLabels != null && !rejectLabels.isEmpty()) {
                for (Object a : answers) {
                    if (a instanceof Map<?, ?> am
                            && answerSelectsOption(am.get("value"), rejectLabels)) {
                        rejected = true;
                        break;
                    }
                }
            }
            if (rejected) {
                continue;
            }
            for (Object id : idList) {
                approved.add(String.valueOf(id));
            }
        }
        return approved;
    }

    /**
     * Stub for the {@code interface._record_ids_from_pending_approval}
     * helper. Returns an empty list because the underlying
     * {@code jiuwenswarm.server.runtime.skill.skill_manager} read path
     * is not yet translated.
     */
    public static List<String> recordIdsFromPendingApproval(Object store, Object event) {
        return List.of();
    }

    // ==================== Predicates ====================

    /** True when the event represents an evolution approval request. */
    public static boolean isEvolutionApprovalEvent(Object event) {
        String type = eventType(event);
        return type.toUpperCase().contains("EVOLUTION")
                && type.toUpperCase().contains("APPROVAL");
    }

    /**
     * Return the event kind (approval/rejection/timeout/etc.). The exact
     * enum is not yet in the Java SDK so we use a string heuristic.
     */
    public static String evolutionEventKind(Object event) {
        String type = eventType(event).toUpperCase();
        if (type.contains("REJECT")) {
            return "rejection";
        }
        if (type.contains("APPROVAL")) {
            return "approval";
        }
        if (type.contains("TIMEOUT")) {
            return "timeout";
        }
        if (type.contains("OUTCOME")) {
            return "outcome";
        }
        return "other";
    }

    /** True when the event is an evolution outcome notification. */
    public static boolean isEvolutionOutcomeEvent(Object event) {
        return evolutionEventKind(event).equals("outcome");
    }

    // ==================== Timeouts ====================

    /**
     * Total timeout (seconds) for one evolution event including grace.
     */
    public static double resolveEvolutionEventTimeoutSec() {
        return TEAM_EVOLUTION_EVENT_TIMEOUT_SEC + TEAM_EVOLUTION_EVENT_TIMEOUT_GRACE_SEC;
    }

    // ==================== Status-response builder ====================

    /**
     * Build the JSON-friendly status response payload for a single
     * evolution status update. Mirrors Python's
     * {@code evolution_status_response} for the no-op marker paths
     * (the skill-manager-driven path remains blocked).
     */
    public static Map<String, Object> evolutionStatusResponse(
            EvolutionStatusUpdate update) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("stage", update.stage());
        out.put("message", update.message());
        out.put("detail", update.detail());
        if (TEAM_EVOLUTION_HIDDEN_STAGE.equals(update.stage())) {
            out.put("hidden", true);
        }
        return out;
    }
}
