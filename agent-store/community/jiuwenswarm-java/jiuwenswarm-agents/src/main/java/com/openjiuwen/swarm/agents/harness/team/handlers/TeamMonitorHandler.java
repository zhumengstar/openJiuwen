/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.team.handlers;

import com.openjiuwen.agentteams.monitor.MemberInfo;
import com.openjiuwen.agentteams.monitor.MessageInfo;
import com.openjiuwen.agentteams.monitor.MonitorEvent;
import com.openjiuwen.agentteams.monitor.MonitorEventType;
import com.openjiuwen.agentteams.monitor.TaskInfo;
import com.openjiuwen.agentteams.monitor.TeamInfo;
import com.openjiuwen.agentteams.monitor.TeamMonitor;

import com.openjiuwen.swarm.agents.harness.team.TeamEventTypes;
import com.openjiuwen.swarm.agents.harness.team.TeamEventTypes.ResolvedEvent;
import com.openjiuwen.swarm.agents.harness.team.TeamEventTypes.TeamEventCategory;
import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Team Monitor handler.
 *
 * <p>Consumes {@link TeamMonitor#events()} and converts team state into
 * frontend-consumable event dicts. Each task event is converged server-side
 * into a fixed status so the frontend reads {@code status} directly and never
 * re-derives it from the event type.
 *
 * <p>Translation of {@code jiuwenswarm/agents/harness/team/handlers/team_monitor_handler.py}.
 *
 * <p>Agent Core Java exposes a synchronous {@code events()} iterator. The
 * handler owns the blocking collector thread and delegates startup and shutdown
 * to the real monitor. Durable fallback snapshots are owned by the server-side
 * {@code TeamRunRepository}; this class no longer exposes the former
 * configuration-global direct-DB helpers.
 */
public class TeamMonitorHandler extends BaseMonitorHandler {

    private static final Logger log = LoggerFactory.getLogger(TeamMonitorHandler.class);

    /**
     * Single server-side convergence point for task status. Each monitor event
     * advances the task to a fixed status; the frontend consumes {@code status}
     * directly and never re-derives it from the event type. Events that carry
     * their own status in the payload override the table default via
     * {@code event.status or ...}. {@code TASK_UPDATED} is intentionally
     * absent: its status is purely payload-driven, so a missing status must
     * leave the task unchanged rather than reset it.
     *
     * <p>The Python {@code MonitorEventType} defines several task
     * sub-states ({@code TASK_STARTED}, {@code TASK_PLAN_REQUEST},
     * {@code TASK_PLAN_RESPONSE}, {@code TASK_RELEASED}, {@code TASK_REVOKED},
     * {@code TASK_SUBMITTED_FOR_REVIEW}, {@code TASK_VERIFIED},
     * {@code TASK_REVISION_REQUESTED}) that are absent from the Java enum.
     * Only the entries whose enum value exists are mapped here; the rest are
     * dropped to keep the table compile-clean. When the Java enum grows, add
     * the missing one-line entries back.
     */
    private static final Map<MonitorEventType, String> TASK_EVENT_STATUS = Map.of(
            MonitorEventType.TASK_CREATED, "pending",
            MonitorEventType.TASK_CLAIMED, "in_progress",
            MonitorEventType.TASK_COMPLETED, "completed",
            MonitorEventType.TASK_CANCELLED, "cancelled",
            MonitorEventType.TASK_UNBLOCKED, "pending");

    /** Upper bound (chars) for a task's title/content carried on events / snapshots. */
    static final int TASK_TEXT_LIMIT_DEFAULT = 4096;

    /** Env var name for overriding {@link #TASK_TEXT_LIMIT_DEFAULT}. */
    static final String TASK_TEXT_LIMIT_ENV = "JIUWENSWARM_TASK_TEXT_LIMIT";

    /** Resolved truncation limit (env-overridable, falls back to the default). */
    private static final int TASK_TEXT_LIMIT = resolveTaskTextLimit();

    /** Task event types that re-query the body (title/content) from the DB. */
    private static final Set<MonitorEventType> TASK_BODY_EVENT_TYPES =
            Set.of(MonitorEventType.TASK_CREATED, MonitorEventType.TASK_UPDATED);

    /**
     * Read the truncation limit from the env, defaulting to
     * {@link #TASK_TEXT_LIMIT_DEFAULT}.
     *
     * <p>A missing, blank, non-integer, or non-positive value falls back to the
     * default (with a warning for a malformed value) so a bad override never
     * disables truncation or crashes class load.
     */
    private static int resolveTaskTextLimit() {
        String raw = System.getenv(TASK_TEXT_LIMIT_ENV);
        if (raw == null || raw.strip().isEmpty()) {
            return TASK_TEXT_LIMIT_DEFAULT;
        }
        int value;
        try {
            value = Integer.parseInt(raw.strip());
        } catch (NumberFormatException e) {
            log.warn("[TeamMonitorHandler] invalid " + TASK_TEXT_LIMIT_ENV
                    + "=" + raw + ", falling back to default " + TASK_TEXT_LIMIT_DEFAULT);
            return TASK_TEXT_LIMIT_DEFAULT;
        }
        if (value <= 0) {
            log.warn("[TeamMonitorHandler] " + TASK_TEXT_LIMIT_ENV + "=" + value
                    + " is non-positive, falling back to default " + TASK_TEXT_LIMIT_DEFAULT);
            return TASK_TEXT_LIMIT_DEFAULT;
        }
        return value;
    }

    /**
     * Truncate a task text field to {@link #TASK_TEXT_LIMIT} with an inline marker.
     *
     * @param value the raw title or content string (may be {@code null})
     * @return {@code (truncatedStr, wasTruncated, originalSize)}; when
     *         {@code value} is null/empty returns
     *         {@code (value, false, 0)}; when
     *         {@code len <= TASK_TEXT_LIMIT} returns {@code (value, false, len)};
     *         else returns {@code (value[:limit] + marker, true, len)}.
     */
    static TruncateResult truncateTaskText(String value) {
        if (value == null || value.isEmpty()) {
            return new TruncateResult(value, false, 0);
        }
        if (value.length() <= TASK_TEXT_LIMIT) {
            return new TruncateResult(value, false, value.length());
        }
        String truncated = value.substring(0, TASK_TEXT_LIMIT)
                + "…(truncated, total " + value.length() + " chars)";
        return new TruncateResult(truncated, true, value.length());
    }

    /** Result of truncating a task text field. */
    record TruncateResult(String value, boolean wasTruncated, int originalSize) {
    }

    /**
     * Expand a task text field into a map with optional truncation flags.
     *
     * <p>Emits {@code {name: truncatedStr}} plus, ONLY when actually
     * truncated, the structured flags {@code {name}_truncated: true} and
     * {@code {name}_original_size: int}. When not truncated, only the
     * {@code {name}} key is present.
     *
     * @param name  the field name
     * @param value the raw value (may be {@code null})
     * @return a mutable map with the field and any truncation flags
     */
    static Map<String, Object> taskTextField(String name, String value) {
        TruncateResult result = truncateTaskText(value);
        Map<String, Object> field = new LinkedHashMap<>();
        field.put(name, result.value());
        if (result.wasTruncated()) {
            field.put(name + "_truncated", true);
            field.put(name + "_original_size", result.originalSize());
        }
        return field;
    }

    /**
     * Create a handler wrapping a monitor for the given session.
     *
     * @param monitor   the Agent Core Java {@link TeamMonitor}
     * @param sessionId session identifier
     */
    public TeamMonitorHandler(TeamMonitor monitor, String sessionId) {
        super(monitor, sessionId);
    }

    // ------------------------------------------------------------------
    // Collect loop — consumes monitor.events()
    // ------------------------------------------------------------------

    /**
     * Background task: collect Monitor events.
     *
     * <p>Drains {@link TeamMonitor#events()} (a synchronous blocking
     * {@link Iterable} in agent-core-java), converts each event to a dict, and
     * pushes it onto {@link #eventQueue}. Exits when {@link #running} flips to
     * false or the monitor stream terminates.
     */
    @Override
    protected void collectEvents() {
        try {
            TeamMonitor monitor = getMonitorTyped();
            Iterable<MonitorEvent> events = monitor.events();
            java.util.Iterator<MonitorEvent> it = events.iterator();
            while (it.hasNext()) {
                MonitorEvent event = it.next();
                if (!isRunning()) {
                    break;
                }
                Map<String, Object> eventDict = convertEventToDict(event);
                if (eventDict != null) {
                    eventQueue.putNowait(eventDict);
                }
            }
        } catch (Exception e) {
            log.warn("[TeamMonitorHandler] event collection failed: session_id="
                    + sessionId + ", error=" + e);
        }
    }

    // ------------------------------------------------------------------
    // Event conversion
    // ------------------------------------------------------------------

    /**
     * Handle a member_spawned event: attach member_id, mode, role, name, and
     * (for external CLI members) cli_agent.
     *
     * <p>{@link MemberInfo} in Agent Core Java does not expose separate
     * {@code role} or {@code cliAgent} fields. Role is derived from the public
     * mode; unavailable CLI metadata is omitted instead of synthesized.
     */
    private Map<String, Object> handleMemberSpawned(Map<String, Object> base, MonitorEvent event) {
        base.put("member_id", event.getMemberId());
        try {
            TeamMonitor monitor = getMonitorTyped();
            if (monitor != null) {
                MemberInfo memberInfo = monitor
                        .getMember(event.getMemberId() == null ? "" : event.getMemberId());
                if (memberInfo != null) {
                    String role = memberRole(memberInfo);
                    base.put("mode", "human_agent".equals(role) ? "human"
                            : (memberInfo.getMode() != null ? memberInfo.getMode() : role));
                    base.put("role", role);
                    String displayName = memberInfo.getName() == null ? "" : memberInfo.getName().strip();
                    if (!displayName.isEmpty()) {
                        base.put("name", displayName);
                    }
                }
            }
        } catch (Exception e) {
            log.warn("[TeamMonitorHandler] get member role failed: member="
                    + event.getMemberId() + ", error=" + e);
        }
        return base;
    }

    /** Handle a member_status_changed event. */
    private static Map<String, Object> handleMemberStatusChanged(Map<String, Object> base, MonitorEvent event) {
        base.put("member_id", event.getMemberId());
        base.put("old_status", event.getOldStatus());
        base.put("new_status", event.getNewStatus());
        return base;
    }

    /** Handle a member_execution_changed event. */
    private static Map<String, Object> handleMemberExecutionChanged(Map<String, Object> base, MonitorEvent event) {
        base.put("member_id", event.getMemberId());
        base.put("old_status", event.getOldStatus());
        base.put("new_status", event.getNewStatus());
        return base;
    }

    /** Handle a member_restarted event. */
    private static Map<String, Object> handleMemberRestarted(Map<String, Object> base, MonitorEvent event) {
        base.put("member_id", event.getMemberId());
        base.put("reason", event.getReason());
        base.put("restart_count", event.getRestartCount());
        return base;
    }

    /** Handle a member_shutdown event. */
    private static Map<String, Object> handleMemberShutdown(Map<String, Object> base, MonitorEvent event) {
        base.put("member_id", event.getMemberId());
        base.put("force", event.getForce());
        return base;
    }

    /**
     * Re-query the task's title/content via the monitor's public API.
     *
     * @param taskId the DB task id carried by the monitor event
     * @return {@code (title, content)} when the task exists, else {@code null}.
     *         On any exception logs a warning and returns {@code null} so the
     *         caller can still emit the event with {@code task_id} +
     *         {@code status} (no body).
     */
    private TaskBody lookupTaskBody(String taskId) {
        TeamMonitor monitor = getMonitorTyped();
        if (taskId == null || taskId.isEmpty()) {
            return null;
        }
        try {
            // TeamMonitor exposes only the board-wide getTasks() public API.
            // Use a deterministic linear scan to honor the Python lookup contract.
            for (TaskInfo task : monitor.getTasks()) {
                if (taskId.equals(task.getTaskId())) {
                    return new TaskBody(task.getTitle(), task.getContent());
                }
            }
            return null;
        } catch (Exception e) {
            log.warn("[TeamMonitorHandler] task body lookup failed: task_id="
                    + taskId + ", error=" + e);
            return null;
        }
    }

    /** A task's (title, content) pair, as resolved by {@link #lookupTaskBody}. */
    record TaskBody(String title, String content) {
    }

    /**
     * Converge every task event into the frontend-ready task shape.
     *
     * <p>The authoritative task status is resolved once here (server-side) so
     * the frontend reads {@code status} directly and never re-derives it from
     * the event type. For {@code TASK_CREATED}/{@code TASK_UPDATED} only, the
     * title/content are re-queried from the DB and attached here so these
     * events become the single source of truth for the task body. Body fields
     * are truncated to {@link #TASK_TEXT_LIMIT} chars with an inline marker +
     * structured flags when over the limit.
     */
    private Map<String, Object> handleTask(Map<String, Object> base, MonitorEvent event) {
        base.put("task_id", event.getTaskId());
        String resolved = event.getStatus() != null ? event.getStatus()
                : TASK_EVENT_STATUS.get(event.getEventType());
        if (resolved != null) {
            base.put("status", resolved);
        }
        if (TASK_BODY_EVENT_TYPES.contains(event.getEventType())
                && event.getTaskId() != null && !event.getTaskId().isEmpty()) {
            TaskBody body = lookupTaskBody(event.getTaskId());
            if (body != null) {
                base.putAll(taskTextField("title", body.title()));
                base.putAll(taskTextField("content", body.content()));
            }
        }
        return base;
    }

    /** Handle a message event: attach message_id, from/to, content, protocol. */
    private Map<String, Object> handleMessage(Map<String, Object> base, MonitorEvent event) {
        MessageDisplay display = getMessageDisplay(event.getMessageId());
        base.put("message_id", event.getMessageId());
        base.put("from_member", event.getFromMember());
        base.put("to_member", event.getToMember());
        base.put("content", display.content());
        base.put("protocol", display.protocol());
        return base;
    }

    /** Handle a broadcast event: attach message_id, from, content, protocol. */
    private Map<String, Object> handleBroadcast(Map<String, Object> base, MonitorEvent event) {
        MessageDisplay display = getMessageDisplay(event.getMessageId());
        base.put("message_id", event.getMessageId());
        base.put("from_member", event.getFromMember());
        base.put("content", display.content());
        base.put("protocol", display.protocol());
        return base;
    }

    /** (content, protocol) pair resolved by {@link #getMessageDisplay}. */
    record MessageDisplay(String content, String protocol) {
    }

    /**
     * Resolve the display content + protocol for a message id.
     *
     * <p>{@link MessageInfo} in Agent Core Java has no
     * {@code protocol} field, so the protocol is always normalized to
     * {@code "plain"}. The Python session-id context manager
     * ({@code set_session_id}/{@code reset_session_id}) has no Java
     * equivalent; the team monitor already pins the team session on its
     * backend, so the context scope is implicit.
     */
    private MessageDisplay getMessageDisplay(String messageId) {
        TeamMonitor monitor = getMonitorTyped();
        if (messageId == null || messageId.isEmpty()) {
            return new MessageDisplay("", "plain");
        }
        try {
            for (MessageInfo message : monitor.getMessages()) {
                if (messageId.equals(message.getMessageId())) {
                    String protocol = normalizeMessageProtocol("plain");
                    String content = normalizeMessageContent(
                            message.getContent() != null ? message.getContent() : "", protocol);
                    return new MessageDisplay(content, protocol);
                }
            }
            return new MessageDisplay("", "plain");
        } catch (Exception e) {
            log.warn("[TeamMonitorHandler] message content lookup failed: message_id="
                    + messageId + ", error=" + e);
            return new MessageDisplay("", "plain");
        }
    }

    /** Normalize a message protocol string to a lower-case non-blank value. */
    static String normalizeMessageProtocol(Object protocol) {
        String value = protocol == null ? "" : String.valueOf(protocol).strip().toLowerCase();
        return value.isEmpty() ? "plain" : value;
    }

    /**
     * Normalize message content for a given protocol.
     *
     * <p>For {@code json} protocol, re-serialize to compact JSON with non-ASCII
     * preserved; on parse failure, return the content unchanged.
     */
    static String normalizeMessageContent(String content, String protocol) {
        if (!"json".equals(protocol) || content == null || content.strip().isEmpty()) {
            return content;
        }
        try {
            // Re-serialize via the shared Jackson mapper to normalize compact JSON
            // with non-ASCII preserved (Python: json.dumps(..., ensure_ascii=False)).
            Object parsed = Json.MAPPER.readValue(content, Object.class);
            return Json.stringify(parsed);
        } catch (Exception e) {
            return content;
        }
    }

    // ------------------------------------------------------------------
    // Event → dict
    // ------------------------------------------------------------------

    /**
     * Convert a {@link MonitorEvent} into the frontend event dict, or
     * {@code null} when the event type is not forwarded.
     */
    private Map<String, Object> convertEventToDict(MonitorEvent event) {
        ResolvedEvent resolved = TeamEventTypes.resolveTeamEvent(event.getEventType());
        if (resolved == null) {
            return null;
        }
        String typeStr = resolved.eventType();
        TeamEventCategory category = resolved.category();

        Map<String, Object> eventData = new LinkedHashMap<>();
        eventData.put("type", typeStr);
        eventData.put("team_id", event.getTeamId());

        if (event.getMemberId() != null) {
            eventData.put("member_id", event.getMemberId());
        }

        if (category == TeamEventCategory.TASK) {
            handleTask(eventData, event);
        } else {
            // Non-task handlers carry distinct fields; dispatch by event type.
            Map<String, Object> handled = dispatchNonTask(eventData, event);
            if (handled == null) {
                return null;
            }
            eventData = handled;
        }

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("event_type", category.getValue());
        envelope.put("session_id", sessionId);
        envelope.put("event", eventData);
        return envelope;
    }

    /**
     * Dispatch a non-task event to its dedicated handler.
     *
     * @return the updated base map, or {@code null} if no handler is registered
     *         for the event type (event is dropped).
     */
    private Map<String, Object> dispatchNonTask(Map<String, Object> base, MonitorEvent event) {
        MonitorEventType type = event.getEventType();
        if (type == null) {
            return null;
        }
        switch (type) {
            case MEMBER_SPAWNED:
                return handleMemberSpawned(base, event);
            case MEMBER_STATUS_CHANGED:
                return handleMemberStatusChanged(base, event);
            case MEMBER_EXECUTION_CHANGED:
                return handleMemberExecutionChanged(base, event);
            case MEMBER_RESTARTED:
                return handleMemberRestarted(base, event);
            case MEMBER_SHUTDOWN:
                return handleMemberShutdown(base, event);
            case MESSAGE:
                return handleMessage(base, event);
            case BROADCAST:
                return handleBroadcast(base, event);
            default:
                return null;
        }
    }

    // ------------------------------------------------------------------
    // Properties and snapshot
    // ------------------------------------------------------------------

    /**
     * Return the team id, or {@code null} when the monitor is absent.
     */
    public String teamId() {
        TeamMonitor monitor = getMonitorTyped();
        if (monitor == null) {
            return null;
        }
        try {
            TeamInfo info = monitor.getTeamInfo().orElse(null);
            return info != null ? info.getTeamId() : null;
        } catch (Exception e) {
            log.warn("[TeamMonitorHandler] teamId() failed: session_id="
                    + sessionId + ", error=" + e);
            return null;
        }
    }

    /**
     * Get the current team state snapshot, used to restore member and task
     * lists after a refresh.
     *
     * @return {@code {members, tasks, team_id}} or {@code null} on failure.
     */
    public Map<String, Object> getTeamSnapshot() {
        TeamMonitor monitor = getMonitorTyped();
        if (monitor == null) {
            return null;
        }
        try {
            List<MemberInfo> members = new ArrayList<>(
                    monitor.getMembers());
            TeamInfo snapshotInfo = monitor.getTeamInfo().orElse(null);
            String leaderName = snapshotInfo != null ? snapshotInfo.getLeaderId() : null;
            if (leaderName != null) {
                members.removeIf(m -> leaderName.equals(m.getMemberId()));
            }
            List<TaskInfo> tasks = monitor.getTasks();
            if (tasks == null) {
                tasks = List.of();
            }

            List<Map<String, Object>> memberList = new ArrayList<>();
            for (MemberInfo m : members) {
                memberList.add(memberInfoToMap(m));
            }
            List<Map<String, Object>> taskList = new ArrayList<>();
            for (TaskInfo t : tasks) {
                taskList.add(taskInfoToMap(t));
            }

            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("members", memberList);
            snapshot.put("tasks", taskList);
            TeamInfo teamInfo = monitor.getTeamInfo().orElse(null);
            snapshot.put("team_id", teamInfo != null ? teamInfo.getTeamId() : null);
            return snapshot;
        } catch (Exception e) {
            log.warn("[TeamMonitorHandler] get_team_snapshot failed: session_id="
                    + sessionId + ", error=" + e);
            return null;
        }
    }

    /**
     * Query only the member list (no tasks).
     *
     * <p>{@link #getTeamSnapshot()} ties members and tasks to the same try; if
     * {@code getTasks()} throws (e.g. the team task table is not yet
     * created/migrated), the whole snapshot returns {@code null}, losing the
     * members too. {@code /join} member validation only needs members, so this
     * narrow method is a graceful-degradation fallback.
     */
    public List<Map<String, Object>> getMemberList() {
        TeamMonitor monitor = getMonitorTyped();
        if (monitor == null) {
            return null;
        }
        try {
            List<MemberInfo> members = new ArrayList<>(
                    monitor.getMembers());
            TeamInfo info = monitor.getTeamInfo().orElse(null);
            String leaderName = info != null ? info.getLeaderId() : null;
            if (leaderName != null) {
                members.removeIf(m -> leaderName.equals(m.getMemberId()));
            }
            List<Map<String, Object>> result = new ArrayList<>();
            for (MemberInfo m : members) {
                result.add(memberInfoToMap(m));
            }
            return result;
        } catch (Exception e) {
            log.warn("[TeamMonitorHandler] get_member_list failed: session_id="
                    + sessionId + ", error=" + e);
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    /** Build the frontend member dict from a {@link MemberInfo}. */
    private static Map<String, Object> memberInfoToMap(MemberInfo m) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("member_id", m.getMemberId());
        map.put("name", m.getName());
        map.put("status", m.getStatus());
        map.put("execution_status", m.getExecutionStatus());
        // MemberMode: build_mode/plan_mode (controls whether leader approval is needed)
        map.put("mode", m.getMode());
        // role field: distinguish human/AI (human_agent/teammate/leader)
        map.put("role", memberRole(m));
        return map;
    }

    /** Build the frontend task dict from a {@link TaskInfo}. */
    private static Map<String, Object> taskInfoToMap(TaskInfo t) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("task_id", t.getTaskId());
        map.put("team_name", t.getTeamId());
        map.putAll(taskTextField("title", t.getTitle()));
        map.putAll(taskTextField("content", t.getContent()));
        map.put("status", t.getStatus());
        map.put("assignee", t.getAssignee());
        map.put("updated_at", t.getUpdatedAt());
        return map;
    }

    /**
     * Extract the member role from a {@link MemberInfo}.
     *
     * <p>{@link MemberInfo} does not expose {@code role}; derive it
     * from {@code mode} as a best-effort stand-in ({@code "human"} mode →
     * {@code "human_agent"}, else {@code "teammate"}).
     */
    private static String memberRole(MemberInfo m) {
        String mode = m.getMode();
        if ("human".equals(mode)) {
            return "human_agent";
        }
        return mode != null ? "teammate" : null;
    }

    /**
     * Cast the base-class {@link #monitor} to {@link TeamMonitor}.
     *
     * <p>The constructor accepts only this monitor type, so the cast cannot
     * fail after construction.
     */
    private TeamMonitor getMonitorTyped() {
        return (TeamMonitor) monitor;
    }
}
